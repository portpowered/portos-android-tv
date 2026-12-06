package com.portoperatingsystem.tv.viewer

import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After

class LeaseHoldTest {
    private val server = MockWebServer().apply { start() }
    private val inline = java.util.concurrent.Executor { it.run() }
    private val ended = CountDownLatch(1)

    @After
    fun stop() = server.shutdown()

    private fun hold(token: () -> String = { "token-1" }) = LeaseHold(
        OkHttpClient.Builder().callTimeout(1, TimeUnit.MILLISECONDS).build(),
        server.url("").toString().trimEnd('/'),
        token,
        inline
    )

    @Test
    fun theHoldIsAGetOfTheRequestsHoldWithTheBearerToken() {
        server.enqueue(MockResponse().setResponseCode(200))

        hold().open("req-1") { ended.countDown() }

        assertTrue(ended.await(5, TimeUnit.SECONDS))
        val request = server.takeRequest()
        assertEquals("GET", request.method)
        assertEquals("/message-requests/req-1/hold", request.path)
        assertEquals("Bearer token-1", request.getHeader("Authorization"))
    }

    @Test
    fun aRequestIdWithSlashesStaysOnePathSegment() {
        server.enqueue(MockResponse().setResponseCode(200))

        hold().open("port1/a/req-1") { ended.countDown() }

        assertTrue(ended.await(5, TimeUnit.SECONDS))
        assertEquals("/message-requests/port1%2Fa%2Freq-1/hold", server.takeRequest().path)
    }

    @Test
    fun aResponseOfAnyStatusEndsTheHold() {
        server.enqueue(MockResponse().setResponseCode(404))

        hold().open("req-1") { ended.countDown() }

        assertTrue(ended.await(5, TimeUnit.SECONDS))
    }

    @Test
    fun aConnectionFailureEndsTheHold() {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))

        hold().open("req-1") { ended.countDown() }

        assertTrue(ended.await(5, TimeUnit.SECONDS))
    }

    @Test
    fun noTokenEndsTheHold() {
        hold({ throw IOException("pair again") }).open("req-1") { ended.countDown() }

        assertTrue(ended.await(5, TimeUnit.SECONDS))
        assertEquals(0, server.requestCount)
    }

    @Test
    fun theHoldIsNotTimedOutWhileTheServerWaits() {
        server.enqueue(MockResponse().setHeadersDelay(300, TimeUnit.MILLISECONDS).setResponseCode(200))

        hold().open("req-1") { ended.countDown() }

        // The client above has a 1 ms call timeout; the hold overrides it, so the 300 ms wait is not a failure.
        assertFalse(ended.await(100, TimeUnit.MILLISECONDS))
        assertTrue(ended.await(5, TimeUnit.SECONDS))
    }

    @Test
    fun cancellingTheHoldReportsNothing() {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))

        val opened = hold().open("req-1") { ended.countDown() }
        server.takeRequest(5, TimeUnit.SECONDS)
        opened.cancel()

        assertFalse(ended.await(500, TimeUnit.MILLISECONDS))
    }
}
