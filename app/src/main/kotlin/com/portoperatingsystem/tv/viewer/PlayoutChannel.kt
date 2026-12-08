package com.portoperatingsystem.tv.viewer

import java.nio.ByteBuffer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.webrtc.DataChannel
import org.webrtc.RTCStatsCollectorCallback

/**
 * The TV's side of a peer's `playout` channel ([PLAYOUT_CHANNEL]): each ping gets a pong ([pongFor]), and every
 * [REPORT_MILLIS] while the channel is open the TV sends a [playoutReport] read through [stats]. The peer uses them
 * to play its own copy of the sound when the TV draws the matching picture. WebRTC calls [onMessage] on its
 * signalling thread and reports go out from [scope]; [lock] keeps every send off a closed channel.
 */
internal class PlayoutChannel(
    private val channel: DataChannel,
    private val scope: CoroutineScope,
    private val stats: (RTCStatsCollectorCallback) -> Unit
) : DataChannel.Observer {
    private val lock = Any()
    private var closed = false
    private var reports: Job? = null

    fun start() {
        channel.registerObserver(this)
        reports = scope.launch {
            while (isActive) {
                delay(REPORT_MILLIS)
                if (channel.state() != DataChannel.State.OPEN) continue
                stats { report ->
                    val entries = report.statsMap.values.map { StatsEntry(it.type, it.members) }
                    playoutReport(entries, System.currentTimeMillis())?.let(::send)
                }
            }
        }
    }

    override fun onBufferedAmountChange(previousAmount: Long) = Unit

    override fun onStateChange() = Unit

    override fun onMessage(buffer: DataChannel.Buffer) {
        if (buffer.binary) return
        val bytes = ByteArray(buffer.data.remaining()).also { buffer.data.get(it) }
        pongFor(String(bytes, Charsets.UTF_8), System.currentTimeMillis())?.let(::send)
    }

    private fun send(text: String) {
        synchronized(lock) {
            if (closed || channel.state() != DataChannel.State.OPEN) return
            channel.send(DataChannel.Buffer(ByteBuffer.wrap(text.toByteArray(Charsets.UTF_8)), false))
        }
    }

    /** Stops the reports and closes the channel; [dispose] frees it once the peer connection has closed. */
    fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            reports?.cancel()
            channel.unregisterObserver()
            channel.close()
        }
    }

    fun dispose() {
        close()
        channel.dispose()
    }

    private companion object {
        const val REPORT_MILLIS = 250L
    }
}
