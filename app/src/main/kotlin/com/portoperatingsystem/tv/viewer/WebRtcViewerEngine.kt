package com.portoperatingsystem.tv.viewer

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.VideoFrame
import org.webrtc.VideoSink
import org.webrtc.VideoTrack
import org.webrtc.audio.JavaAudioDeviceModule

/** Forwards the remote video to whatever screen is showing it now; frames are dropped while there is none. */
internal class SwitchableSink : VideoSink {
    @Volatile var target: VideoSink? = null

    override fun onFrame(frame: VideoFrame) {
        target?.onFrame(frame)
    }
}

/** The observer callbacks the viewer has no use for; a receive-only, non-trickle peer needs only a few. */
internal abstract class IgnoringObserver : PeerConnection.Observer {
    override fun onSignalingChange(state: PeerConnection.SignalingState) = Unit

    override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit

    override fun onIceCandidate(candidate: IceCandidate) = Unit

    override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>) = Unit

    override fun onAddStream(stream: MediaStream) = Unit

    override fun onRemoveStream(stream: MediaStream) = Unit

    override fun onDataChannel(channel: DataChannel) = Unit

    override fun onRenegotiationNeeded() = Unit

    override fun onAddTrack(receiver: RtpReceiver, streams: Array<out MediaStream>) = Unit
}

/**
 * The real WebRTC behind [ViewerEngine] (the native library is not loaded in unit tests, so the state machine is
 * tested against a fake). Each view gets its own factory with hardware video decoding, [JavaAudioDeviceModule] audio
 * and a unified-plan, receive-only peer connection; [egl] and [sink] outlive the views because the viewer screen
 * draws with them. Stats are polled every [STATS_MILLIS] to tell the controller that media is arriving.
 */
internal class WebRtcViewerEngine(private val context: Context, private val scope: CoroutineScope) : ViewerEngine {
    /** The EGL context the decoders and the viewer screen's renderer share. */
    val egl: EglBase by lazy { EglBase.create() }

    /** Where the remote video goes: the viewer screen sets [SwitchableSink.target] while it is started. */
    val sink = SwitchableSink()

    private val initialized: Boolean by lazy {
        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(
                context.applicationContext
            ).createInitializationOptions()
        )
        true
    }

    override fun open(offerSdp: String, events: PeerEvents): ViewerPeer {
        check(initialized)
        return WebRtcPeer(context.applicationContext, egl, sink, events, scope).also { it.start(offerSdp) }
    }

    private companion object {
        const val STATS_MILLIS = 2_000L
    }

    /** One view's peer connection. Every call comes from the controller's thread. */
    private class WebRtcPeer(
        context: Context,
        egl: EglBase,
        private val sink: VideoSink,
        private val events: PeerEvents,
        private val scope: CoroutineScope
    ) : IgnoringObserver(),
        ViewerPeer {
        private val audio = JavaAudioDeviceModule.builder(context).createAudioDeviceModule()
        private val factory = PeerConnectionFactory.builder()
            .setAudioDeviceModule(audio)
            .setVideoDecoderFactory(DefaultVideoDecoderFactory(egl.eglBaseContext))
            .setVideoEncoderFactory(DefaultVideoEncoderFactory(egl.eglBaseContext, true, true))
            .createPeerConnectionFactory()
        private val tracks = mutableListOf<VideoTrack>()

        @Volatile private var connection: PeerConnection? = null
        private var stats: Job? = null
        private var bytes = 0L
        private var closed = false

        fun start(offer: String) {
            val config = PeerConnection.RTCConfiguration(emptyList()).apply {
                sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
                // Non-trickle: the answer carries every candidate, so gathering happens once.
                continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_ONCE
            }
            val created = factory.createPeerConnection(config, this)
            if (created == null) {
                events.rejected("the WebRTC peer connection could not be created")
                return
            }
            connection = created
            created.setRemoteDescription(
                Step("set the offer") { answerOffer(created) },
                SessionDescription(SessionDescription.Type.OFFER, offer)
            )
            stats = scope.launch { pollStats() }
        }

        private fun answerOffer(created: PeerConnection) {
            if (created.receivers.isEmpty()) {
                events.rejected("the offer has no stream the viewer can receive")
                return
            }
            created.createAnswer(
                Step("create the answer") { description ->
                    created.setLocalDescription(Step("set the answer") {}, requireNotNull(description))
                },
                MediaConstraints()
            )
        }

        override fun close() {
            if (closed) return
            closed = true
            stats?.cancel()
            tracks.forEach { it.removeSink(sink) }
            tracks.clear()
            connection?.close()
            connection?.dispose()
            connection = null
            factory.dispose()
            audio.release()
        }

        private suspend fun pollStats() {
            while (scope.isActive) {
                delay(STATS_MILLIS)
                val current = connection ?: continue
                current.getStats { report ->
                    val received = report.statsMap.values
                        .filter { it.type == "inbound-rtp" }
                        .sumOf { (it.members["bytesReceived"] as? Number)?.toLong() ?: 0L }
                    if (received > bytes) events.mediaFlowing()
                    bytes = received
                }
            }
        }

        override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) {
            if (state != PeerConnection.IceGatheringState.COMPLETE) return
            val answer = connection?.localDescription?.description
            if (answer == null) events.rejected("no answer after ICE gathering") else events.answered(answer)
        }

        override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) {
            if (state == PeerConnection.IceConnectionState.FAILED) events.failed()
        }

        override fun onConnectionChange(state: PeerConnection.PeerConnectionState) {
            when (state) {
                PeerConnection.PeerConnectionState.CONNECTED -> events.connected()
                PeerConnection.PeerConnectionState.FAILED -> events.failed()
                else -> Unit
            }
        }

        override fun onTrack(transceiver: RtpTransceiver) {
            (transceiver.receiver.track() as? VideoTrack)?.let {
                it.addSink(sink)
                tracks += it
            }
        }

        /** An SDP step: [next] runs on success; a failure rejects the offer with the library's text. */
        private inner class Step(private val what: String, private val next: (SessionDescription?) -> Unit) :
            SdpObserver {
            override fun onCreateSuccess(description: SessionDescription) = next(description)

            override fun onSetSuccess() = next(null)

            override fun onCreateFailure(error: String?) = events.rejected("could not $what: $error")

            override fun onSetFailure(error: String?) = events.rejected("could not $what: $error")
        }
    }
}
