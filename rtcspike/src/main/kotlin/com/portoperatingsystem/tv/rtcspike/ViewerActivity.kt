package com.portoperatingsystem.tv.rtcspike

import android.app.Activity
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import android.view.WindowManager
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RendererCommon
import org.webrtc.RtpReceiver
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceViewRenderer
import org.webrtc.VideoTrack
import org.webrtc.audio.JavaAudioDeviceModule

/**
 * Receive-only WebRTC viewer: takes a full SDP offer (base64 in the `offer` extra), answers it without
 * trickle, logs the answer for the driver to read and renders the remote video full screen. Everything it
 * learns goes to logcat under [TAG] so the driver can measure it.
 */
class ViewerActivity : Activity() {
    private val egl: EglBase = EglBase.create()
    private val main = Handler(Looper.getMainLooper())
    private lateinit var renderer: SurfaceViewRenderer
    private var factory: PeerConnectionFactory? = null
    private var peer: PeerConnection? = null
    private var startedAt = 0L
    private var answered = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        startedAt = SystemClock.elapsedRealtime()
        renderer = SurfaceViewRenderer(this)
        setContentView(renderer)
        renderer.init(
            egl.eglBaseContext,
            object : RendererCommon.RendererEvents {
                override fun onFirstFrameRendered() {
                    Log.i(TAG, "FIRST_FRAME ms=${SystemClock.elapsedRealtime() - startedAt}")
                }

                override fun onFrameResolutionChanged(width: Int, height: Int, rotation: Int) {
                    Log.i(TAG, "RESOLUTION ${width}x$height rotation=$rotation")
                }
            }
        )
        renderer.setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FIT)
        renderer.setEnableHardwareScaler(true)
        val offer = intent.getStringExtra(EXTRA_OFFER)
        if (offer == null) {
            Log.e(TAG, "FAILED no offer extra")
            finish()
            return
        }
        start(String(Base64.decode(offer, Base64.DEFAULT), Charsets.UTF_8))
    }

    private fun start(offer: String) {
        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(applicationContext).createInitializationOptions()
        )
        val created =
            PeerConnectionFactory
                .builder()
                .setAudioDeviceModule(JavaAudioDeviceModule.builder(applicationContext).createAudioDeviceModule())
                .setVideoDecoderFactory(DefaultVideoDecoderFactory(egl.eglBaseContext))
                .setVideoEncoderFactory(DefaultVideoEncoderFactory(egl.eglBaseContext, true, true))
                .createPeerConnectionFactory()
        factory = created
        val config =
            PeerConnection.RTCConfiguration(emptyList()).apply {
                sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
                continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_ONCE
            }
        peer = created.createPeerConnection(config, Observer())
        peer?.setRemoteDescription(
            Sdp("set-offer") { createAnswer() },
            SessionDescription(SessionDescription.Type.OFFER, offer)
        )
    }

    private fun createAnswer() {
        peer?.createAnswer(
            Sdp("create-answer") { description ->
                if (description != null) {
                    peer?.setLocalDescription(
                        Sdp("set-answer") {
                            main.postDelayed({ emitAnswer() }, GATHER_TIMEOUT_MS)
                        },
                        description
                    )
                }
            },
            MediaConstraints()
        )
    }

    private fun emitAnswer() {
        main.post {
            if (answered) return@post
            val local = peer?.localDescription ?: return@post
            answered = true
            val encoded = Base64.encodeToString(local.description.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
            Log.i(TAG, "ANSWER_BEGIN ms=${SystemClock.elapsedRealtime() - startedAt} bytes=${local.description.length}")
            encoded.chunked(ANSWER_CHUNK).forEach { Log.i(TAG, "ANSWER_PART $it") }
            Log.i(TAG, "ANSWER_END")
            main.postDelayed(::logStats, STATS_EVERY_MS)
        }
    }

    private fun logStats() {
        val current = peer ?: return
        current.getStats { report ->
            report.statsMap.values
                .filter { it.type == "inbound-rtp" }
                .forEach { stat ->
                    val m = stat.members
                    Log.i(
                        TAG,
                        "STATS kind=${m["kind"]} decoder=${m["decoderImplementation"]} " +
                            "framesDecoded=${m["framesDecoded"]} fps=${m["framesPerSecond"]} " +
                            "size=${m["frameWidth"]}x${m["frameHeight"]} packetsLost=${m["packetsLost"]} " +
                            "jitter=${m["jitter"]} bytes=${m["bytesReceived"]} " +
                            "decodeMs=${m["totalDecodeTime"]} jbDelay=${m["jitterBufferDelay"]} " +
                            "jbEmitted=${m["jitterBufferEmittedCount"]} freezes=${m["freezeCount"]}"
                    )
                }
        }
        main.postDelayed(::logStats, STATS_EVERY_MS)
    }

    override fun onDestroy() {
        main.removeCallbacksAndMessages(null)
        peer?.close()
        peer = null
        factory?.dispose()
        factory = null
        renderer.release()
        egl.release()
        Log.i(TAG, "CLOSED")
        super.onDestroy()
    }

    private inner class Observer : PeerConnection.Observer {
        override fun onSignalingChange(state: PeerConnection.SignalingState) = Unit

        override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) {
            Log.i(TAG, "ICE $state ms=${SystemClock.elapsedRealtime() - startedAt}")
        }

        override fun onConnectionChange(state: PeerConnection.PeerConnectionState) {
            Log.i(TAG, "PEER $state ms=${SystemClock.elapsedRealtime() - startedAt}")
        }

        override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit

        override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) {
            if (state == PeerConnection.IceGatheringState.COMPLETE) emitAnswer()
        }

        override fun onIceCandidate(candidate: IceCandidate) = Unit

        override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>) = Unit

        override fun onAddStream(stream: MediaStream) = Unit

        override fun onRemoveStream(stream: MediaStream) = Unit

        override fun onDataChannel(channel: DataChannel) = Unit

        override fun onRenegotiationNeeded() = Unit

        override fun onAddTrack(receiver: RtpReceiver, streams: Array<out MediaStream>) = Unit

        override fun onTrack(transceiver: RtpTransceiver) {
            val track = transceiver.receiver.track()
            Log.i(TAG, "TRACK kind=${track?.kind()}")
            if (track is VideoTrack) main.post { track.addSink(renderer) }
        }
    }

    private class Sdp(private val step: String, private val onSuccess: (SessionDescription?) -> Unit) : SdpObserver {
        override fun onCreateSuccess(description: SessionDescription) = onSuccess(description)

        override fun onSetSuccess() = onSuccess(null)

        override fun onCreateFailure(error: String?) {
            Log.e(TAG, "FAILED $step $error")
        }

        override fun onSetFailure(error: String?) {
            Log.e(TAG, "FAILED $step $error")
        }
    }

    private companion object {
        const val TAG = "RtcViewerSpike"
        const val EXTRA_OFFER = "offer"
        const val ANSWER_CHUNK = 800
        const val GATHER_TIMEOUT_MS = 3_000L
        const val STATS_EVERY_MS = 2_000L
    }
}
