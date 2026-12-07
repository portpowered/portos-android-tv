package com.portoperatingsystem.tv.viewer

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/**
 * The one view the TV holds: a state machine over `view-session-with-offer`, `view-session-for-answer`,
 * `complete-viewing-with-answer`, `send-viewing-data`, `stop-viewing`, the peer's events, the hold on the session's
 * message request and the timers (5 s to answer or to gather an offer, 35 s for the caller's answer to an offer, 15 s
 * without media, `maxDuration`). Every
 * entry point only queues work on [scope], which must run one task at a time (a single-threaded dispatcher), so the
 * view's state is touched by one thread and the peer's own threads never race it.
 *
 * A view that never answered is told to Port OS with `view-session-failed`; one that had answered ends with
 * `viewing-ended`. A view the TV offered counts as answered once its offer is posted. A new view replaces the
 * current one.
 */
@Suppress("LongParameterList") // Each parameter is a distinct collaborator, wired once in AppGraph.
internal class ViewerController(
    private val scope: CoroutineScope,
    private val engine: ViewerEngine,
    private val outbox: ViewerOutbox,
    private val holds: HoldOpener,
    private val effects: ViewerEffects,
    private val timing: ViewerTiming = ViewerTiming()
) {
    private val mutableStatus = MutableStateFlow(ViewerStatus.IDLE)
    private var current: ActiveView? = null

    /** What the viewer is doing; the viewer screen watches it and closes when it is idle. */
    val status: StateFlow<ViewerStatus> = mutableStatus

    /** Handles a gateway frame of the `rtc-viewer` namespace. */
    fun receive(frame: ViewerFrame) {
        scope.launch {
            when (frame) {
                is ViewerFrame.View -> start(frame.request)
                is ViewerFrame.Offer -> startOffer(frame.request)
                is ViewerFrame.Answer -> applyAnswer(frame)
                is ViewerFrame.Send -> sendData(frame)
                is ViewerFrame.Rejected -> outbox.failed(
                    frame.rejection.commandId,
                    frame.rejection.viewId,
                    frame.rejection.code,
                    frame.rejection.message
                )
                is ViewerFrame.Stop -> current?.takeIf { it.request.viewId == frame.viewId }?.let {
                    end(it, ViewEnd.STOPPED_BY_REQUEST)
                }
            }
        }
    }

    /** Back or Home on the viewer screen. */
    fun userLeft() {
        scope.launch { current?.let { end(it, ViewEnd.STOPPED_BY_USER) } }
    }

    /** One view and what it holds. Touched only on [scope]. */
    internal inner class ActiveView(val request: ViewRequest, val offer: OfferRequest? = null) : PeerEvents {
        var peer: ViewerPeer? = null
        var answerCommandId: String? = null
        var hold: Cancellable? = null
        var hasAnswered = false
        var connected = false
        var playing = false
        var answerTimer: Job? = null
        var durationTimer: Job? = null
        var mediaTimer: Job? = null

        override fun answered(sdp: String) = onPeer { answer(this, sdp) }

        override fun offered(sdp: String) = onPeer { offerReady(sdp) }

        override fun answerApplied() = onPeer { answerAccepted() }

        override fun rejected(message: String) = onPeer {
            val answering = answerCommandId
            when {
                answering != null -> failAnswer(answering, message)
                !hasAnswered -> fail(this, ViewFailure.OFFER_REJECTED, message)
            }
        }

        override fun connected() = onPeer {
            connected = true
            watchMedia(this)
        }

        override fun failed() = onPeer { if (hasAnswered) end(this, ViewEnd.CONNECTION_LOST) }

        override fun mediaFlowing() = onPeer {
            if (connected) watchMedia(this)
            if (!playing) {
                playing = true
                publish()
            }
        }

        // The offer is complete: post it and wait for the caller's answer, longer than the deadline it announced.
        fun offerReady(sdp: String) {
            if (hasAnswered) return
            hasAnswered = true
            answerTimer?.cancel()
            answerTimer = scope.launch {
                delay(timing.callerAnswerMillis)
                end(this@ActiveView, ViewEnd.NO_ANSWER)
            }
            outbox.offer(request.commandId, request.viewId, sdp) { delivered ->
                scope.launch {
                    if (current === this@ActiveView && !delivered) {
                        Log.w(TAG, "the offer for ${request.viewId} was not delivered; dropping the view")
                        drop(this@ActiveView)
                    }
                }
            }
        }

        // The caller's answer applied: from here the view is an answered view.
        fun answerAccepted() {
            val commandId = answerCommandId ?: return
            durationTimer = scope.launch {
                delay(request.maxDurationSeconds * MILLIS)
                end(this@ActiveView, ViewEnd.MAX_DURATION)
            }
            effects.show()
            outbox.accepted(commandId, request.viewId)
        }

        // The answer did not apply: the view cannot connect, so it is dropped after telling the caller.
        fun failAnswer(commandId: String, message: String) {
            outbox.failed(commandId, request.viewId, ViewFailure.ANSWER_REJECTED, message)
            drop(this)
        }

        /** An offered view that has posted its offer and has not been given an answer yet. */
        val awaitsAnswer get() = offer != null && hasAnswered && answerCommandId == null

        // Peer events arrive on the peer's threads; run them on the controller's, and only for the view still held.
        private fun onPeer(action: ActiveView.() -> Unit) {
            scope.launch { if (current === this@ActiveView) action() }
        }
    }

    private fun start(request: ViewRequest) {
        val view = admit(ActiveView(request), ViewFailure.ANSWER_TIMEOUT) ?: return
        view.peer = engine.open(request.offerSdp, view)
    }

    private fun startOffer(offer: OfferRequest) {
        val request = ViewRequest(offer.commandId, offer.viewId, "", null, offer.title, offer.maxDurationSeconds)
        val view = admit(ActiveView(request, offer), ViewFailure.OFFER_TIMEOUT) ?: return
        view.peer = engine.offer(offer, view)
    }

    // Replaces the current view with [view] and starts its gathering timer; null when the TV may not show a screen.
    private fun admit(view: ActiveView, timeout: ViewFailure): ActiveView? {
        val request = view.request
        current?.let { end(it, ViewEnd.REPLACED, publish = false) }
        if (!effects.canShow()) {
            outbox.failed(
                request.commandId,
                request.viewId,
                ViewFailure.OFFER_REJECTED,
                "the TV may not open a screen from the background"
            )
            publish()
            return null
        }
        current = view
        view.answerTimer = scope.launch {
            delay(timing.answerTimeoutMillis)
            if (!view.hasAnswered) fail(view, timeout, "ICE gathering did not finish in time")
        }
        publish()
        return view
    }

    private fun applyAnswer(frame: ViewerFrame.Answer) {
        val view = current?.takeIf { it.request.viewId == frame.viewId }
        val peer = view?.peer as? OfferedPeer
        if (view == null || peer == null || !view.awaitsAnswer) {
            outbox.failed(
                frame.commandId,
                frame.viewId,
                ViewFailure.ANSWER_REJECTED,
                "no offered view ${frame.viewId} is waiting for an answer"
            )
            return
        }
        view.answerCommandId = frame.commandId
        view.answerTimer?.cancel()
        peer.applyAnswer(frame.sdp)
    }

    private fun sendData(frame: ViewerFrame.Send) {
        val view = current?.takeIf { it.request.viewId == frame.viewId && it.offer != null }
        val peer = view?.peer as? OfferedPeer
        if (peer == null || !peer.send(frame.channel, frame.data)) {
            Log.d(TAG, "dropped data for ${frame.viewId} on ${frame.channel}: no open channel")
        }
    }

    internal fun answer(view: ActiveView, sdp: String) {
        if (view.hasAnswered) return
        view.hasAnswered = true
        view.answerTimer?.cancel()
        view.durationTimer = scope.launch {
            delay(view.request.maxDurationSeconds * MILLIS)
            end(view, ViewEnd.MAX_DURATION)
        }
        effects.show()
        outbox.answer(view.request.commandId, view.request.viewId, sdp) { delivered ->
            scope.launch { if (current === view) afterAnswer(view, delivered) }
        }
    }

    private fun afterAnswer(view: ActiveView, delivered: Boolean) {
        if (!delivered) {
            // Port OS never saw the answer, so it is waiting for the command's own timeout: there is no view to end.
            Log.w(TAG, "the answer for ${view.request.viewId} was not delivered; dropping the view")
            drop(view)
            return
        }
        // A peer that is not a Port OS shared session sends no lease: there is nothing to hold.
        val lease = view.request.messageRequest ?: return
        view.hold = holds.open(lease) {
            scope.launch { if (current === view) end(view, ViewEnd.SESSION_ENDED) }
        }
    }

    // No media for noMediaMillis after the connection or after the last media: the connection is lost.
    internal fun watchMedia(view: ActiveView) {
        view.mediaTimer?.cancel()
        view.mediaTimer = scope.launch {
            delay(timing.noMediaMillis)
            end(view, ViewEnd.CONNECTION_LOST)
        }
    }

    internal fun fail(view: ActiveView, code: ViewFailure, message: String) {
        outbox.failed(view.request.commandId, view.request.viewId, code, message)
        drop(view)
    }

    internal fun end(view: ActiveView, reason: ViewEnd, publish: Boolean = true) {
        if (view.hasAnswered) {
            outbox.ended(view.request.viewId, reason)
        } else {
            outbox.failed(
                view.request.commandId,
                view.request.viewId,
                ViewFailure.OFFER_REJECTED,
                "the view ended before it answered: $reason"
            )
        }
        drop(view, publish)
    }

    // Releases everything the view holds and forgets it; sends nothing.
    internal fun drop(view: ActiveView, publish: Boolean = true) {
        listOf(view.answerTimer, view.durationTimer, view.mediaTimer).forEach { it?.cancel() }
        view.hold?.cancel()
        view.peer?.close()
        if (current === view) current = null
        if (publish) publish()
    }

    internal fun publish() {
        val view = current
        val next = when {
            view == null -> ViewerStatus.IDLE
            else -> ViewerStatus(
                if (view.playing) ViewerState.PLAYING else ViewerState.CONNECTING,
                view.request.viewId,
                view.request.title
            )
        }
        if (mutableStatus.value != next) {
            mutableStatus.value = next
            effects.stateChanged()
        }
    }

    private companion object {
        const val TAG = "PortOsViewer"
        const val MILLIS = 1000L
    }
}
