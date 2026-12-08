package com.portoperatingsystem.tv.viewer

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.MediaRecorder
import android.util.Log
import java.nio.ByteBuffer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.webrtc.AudioSource
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpCapabilities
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
 * The direction the TV answers an offer's audio with: it sends its microphone only when the offer asks to receive
 * audio (`sendrecv` or `recvonly`) and the TV has a microphone it may open; otherwise it only receives. Null when
 * the TV sends nothing. [offerSdp]'s first audio section decides; a section without a direction is `sendrecv`.
 */
internal fun microphoneDirection(offerSdp: String, microphone: Boolean): RtpTransceiver.RtpTransceiverDirection? {
    if (!microphone) return null
    val audio = offerSdp.lines().map { it.trimEnd('\r') }.dropWhile { !it.startsWith("m=audio") }
    if (audio.isEmpty()) return null
    val section = listOf(audio.first()) + audio.drop(1).takeWhile { !it.startsWith("m=") }
    return when {
        "a=recvonly" in section -> RtpTransceiver.RtpTransceiverDirection.SEND_ONLY
        "a=sendonly" in section || "a=inactive" in section -> null
        else -> RtpTransceiver.RtpTransceiverDirection.SEND_RECV
    }
}

/**
 * [codecs] with the H.264 ones first (the TV decodes H.264 in hardware), every other codec after them in their
 * original order. Matching is by codec name, since the receiver capabilities list each profile separately.
 */
internal fun h264First(codecs: List<RtpCapabilities.CodecCapability>): List<RtpCapabilities.CodecCapability> {
    val (h264, others) = codecs.partition { it.name.equals("H264", ignoreCase = true) }
    return h264 + others
}

/**
 * Puts H.264 first in [video]'s codec preferences: [factory]'s receiver capabilities list every codec the TV can
 * decode. A library that refuses the list leaves the default order.
 */
internal fun preferH264(factory: PeerConnectionFactory, video: RtpTransceiver?) {
    try {
        val codecs = factory.getRtpReceiverCapabilities(MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO).codecs
        video?.setCodecPreferences(h264First(codecs))
    } catch (error: IllegalArgumentException) {
        Log.w("PortOsViewer", "the H.264 codec preference was not applied: ${error.message}")
    }
}

/** Whether the TV has a microphone and the app may record from it (RECORD_AUDIO is granted in the TV's settings). */
internal fun Context.microphoneAvailable(): Boolean =
    packageManager.hasSystemFeature(PackageManager.FEATURE_MICROPHONE) &&
        checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

/**
 * The real WebRTC behind [ViewerEngine] (the native library is not loaded in unit tests, so the state machine is
 * tested against a fake). Each view gets its own factory with hardware video decoding, [JavaAudioDeviceModule] audio
 * and a unified-plan peer connection that receives what the offer sends and, when the offer asks for audio and the
 * TV has a microphone ([microphoneDirection]), sends the microphone with echo cancellation; [egl] and [sink] outlive
 * the views because the viewer screen draws with them. Stats are polled every [STATS_MILLIS] to tell the controller
 * that media is arriving.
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

    override fun offer(request: OfferRequest, events: PeerEvents): OfferedPeer {
        check(initialized)
        return WebRtcPeer(context.applicationContext, egl, sink, events, scope).also { it.startOffer(request) }
    }

    private companion object {
        const val STATS_MILLIS = 2_000L
        const val MICROPHONE_TRACK = "microphone"
    }

    /** One view's peer connection. Every call comes from the controller's thread. */
    private class WebRtcPeer(
        context: Context,
        egl: EglBase,
        private val sink: VideoSink,
        private val events: PeerEvents,
        private val scope: CoroutineScope
    ) : IgnoringObserver(),
        OfferedPeer {
        private val microphone = context.microphoneAvailable()

        // Voice-communication capture with the platform's echo canceller and noise suppressor where the TV has them;
        // WebRTC's own echo cancellation runs on the capture as well (see sendMicrophone), so the TV's speakers
        // playing the far end are not sent back to it.
        private val audio = JavaAudioDeviceModule.builder(context)
            .setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
            .setUseHardwareAcousticEchoCanceler(true)
            .setUseHardwareNoiseSuppressor(true)
            .createAudioDeviceModule()
        private val factory = PeerConnectionFactory.builder()
            .setAudioDeviceModule(audio)
            .setVideoDecoderFactory(DefaultVideoDecoderFactory(egl.eglBaseContext))
            .setVideoEncoderFactory(DefaultVideoEncoderFactory(egl.eglBaseContext, true, true))
            .createPeerConnectionFactory()
        private val tracks = mutableListOf<VideoTrack>()
        private var microphoneSource: AudioSource? = null
        private var offerSdp = ""
        private var offering = false
        private var gathered = false
        private val channels = mutableMapOf<String, DataChannel>()

        @Volatile private var connection: PeerConnection? = null

        @Volatile private var playout: PlayoutChannel? = null
        private var stats: Job? = null
        private var bytes = 0L
        private var closed = false

        private fun create(): PeerConnection? {
            val config = PeerConnection.RTCConfiguration(emptyList()).apply {
                sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
                // Non-trickle: the answer carries every candidate, so gathering happens once.
                continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_ONCE
            }
            val created = factory.createPeerConnection(config, this)
            if (created == null) events.rejected("the WebRTC peer connection could not be created")
            connection = created
            return created
        }

        /** Makes the offer: receive-only video (H.264 first) and audio, and the negotiated data channels. */
        fun startOffer(request: OfferRequest) {
            val created = create() ?: return
            offering = true
            val receiveOnly = RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.RECV_ONLY)
            val video = created.addTransceiver(MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO, receiveOnly)
            created.addTransceiver(MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO, receiveOnly)
            preferH264(factory, video)
            val opened = request.dataChannels.all { spec ->
                val init = DataChannel.Init().apply {
                    ordered = true
                    negotiated = true
                    id = spec.id
                }
                created.createDataChannel(spec.label, init)?.also { channels[spec.label] = it } != null
            }
            if (!opened) {
                events.rejected("a data channel could not be created")
                return
            }
            created.createOffer(
                Step("create the offer") { description ->
                    created.setLocalDescription(Step("set the offer") {}, requireNotNull(description))
                },
                MediaConstraints()
            )
            stats = scope.launch { pollStats() }
        }

        override fun applyAnswer(sdp: String) {
            val current = connection
            if (current == null) {
                events.rejected("the peer connection is closed")
                return
            }
            current.setRemoteDescription(
                Step("set the answer") { events.answerApplied() },
                SessionDescription(SessionDescription.Type.ANSWER, sdp)
            )
        }

        override fun send(channel: String, data: String): Boolean {
            val target = channels[channel]
            if (closed || target == null || target.state() != DataChannel.State.OPEN) return false
            return target.send(DataChannel.Buffer(ByteBuffer.wrap(data.toByteArray(Charsets.UTF_8)), false))
        }

        fun start(offer: String) {
            val created = create() ?: return
            offerSdp = offer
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
            microphoneDirection(offerSdp, microphone)?.let { sendMicrophone(created, it) }
            created.createAnswer(
                Step("create the answer") { description ->
                    created.setLocalDescription(Step("set the answer") {}, requireNotNull(description))
                },
                MediaConstraints()
            )
        }

        // Puts the microphone on the offer's first audio transceiver, which otherwise answers receive-only.
        private fun sendMicrophone(created: PeerConnection, direction: RtpTransceiver.RtpTransceiverDirection) {
            val transceiver = created.transceivers.firstOrNull {
                it.mediaType == MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO
            } ?: return
            val constraints = MediaConstraints().apply {
                listOf("googEchoCancellation", "googNoiseSuppression", "googAutoGainControl", "googHighpassFilter")
                    .forEach { mandatory += MediaConstraints.KeyValuePair(it, "true") }
            }
            val source = factory.createAudioSource(constraints).also { microphoneSource = it }
            // The sender owns the track and disposes it with the connection; the source is disposed in close.
            transceiver.sender.setTrack(factory.createAudioTrack(MICROPHONE_TRACK, source), true)
            transceiver.direction = direction
        }

        override fun close() {
            if (closed) return
            closed = true
            stats?.cancel()
            tracks.forEach { it.removeSink(sink) }
            tracks.clear()
            channels.values.forEach { it.close() }
            playout?.close()
            connection?.close()
            channels.values.forEach { it.dispose() }
            playout?.dispose()
            playout = null
            channels.clear()
            connection?.dispose()
            connection = null
            microphoneSource?.dispose()
            microphoneSource = null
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
            if (state != PeerConnection.IceGatheringState.COMPLETE || gathered) return
            gathered = true
            val local = connection?.localDescription?.description
            when {
                local == null -> events.rejected("no local description after ICE gathering")
                offering -> events.offered(local)
                else -> events.answered(local)
            }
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

        // A peer that offers a `playout` channel hears when the TV draws its video (PlayoutChannel); other channels
        // the far end opens are ignored. WebRTC calls this on its signalling thread.
        override fun onDataChannel(channel: DataChannel) {
            if (channel.label() != PLAYOUT_CHANNEL || closed || playout != null) {
                channel.dispose()
                return
            }
            playout = PlayoutChannel(channel, scope) { callback -> connection?.getStats(callback) }.also { it.start() }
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
