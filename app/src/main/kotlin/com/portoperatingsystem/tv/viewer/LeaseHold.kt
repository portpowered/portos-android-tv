package com.portoperatingsystem.tv.viewer

import java.io.IOException
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

/**
 * Holds `GET {baseUrl}/message-requests/{id}/hold` with the TV's access token and no timeout. The server keeps the
 * request open while the session lives, so any response (of any status) or any failure of the call means the session
 * is over. Cancelling the call is how the TV gives the session up, and it reports nothing.
 *
 * The token comes from [accessToken], which may refresh it over the network, so it runs on [background].
 */
internal class LeaseHold(
    http: OkHttpClient,
    private val baseUrl: String,
    private val accessToken: () -> String,
    private val background: Executor
) : HoldOpener {
    // No call timeout and no read timeout: the response is not due until the session ends.
    private val client = http.newBuilder().callTimeout(0, TimeUnit.MILLISECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    override fun open(messageRequest: String, onEnded: () -> Unit): Cancellable {
        val cancelled = AtomicBoolean(false)
        var call: Call? = null
        val lock = Any()
        background.execute {
            val token = try {
                accessToken()
            } catch (_: IOException) {
                // No token (the TV must pair again, or Port OS is unreachable): the session cannot be held.
                if (!cancelled.get()) onEnded()
                return@execute
            }
            synchronized(lock) {
                if (cancelled.get()) return@execute
                call = client.newCall(request(messageRequest, token)).also {
                    it.enqueue(Ended(cancelled, onEnded))
                }
            }
        }
        return Cancellable {
            cancelled.set(true)
            synchronized(lock) { call?.cancel() }
        }
    }

    private fun request(messageRequest: String, token: String): Request = Request.Builder()
        .url(
            baseUrl.toHttpUrl().newBuilder()
                .addPathSegment("message-requests")
                .addPathSegment(messageRequest)
                .addPathSegment("hold")
                .build()
        )
        .header("Authorization", "Bearer $token")
        .get()
        .build()

    private class Ended(private val cancelled: AtomicBoolean, private val onEnded: () -> Unit) : Callback {
        override fun onResponse(call: Call, response: Response) {
            response.close()
            if (!cancelled.get()) onEnded()
        }

        override fun onFailure(call: Call, e: IOException) {
            if (!cancelled.get()) onEnded()
        }
    }
}
