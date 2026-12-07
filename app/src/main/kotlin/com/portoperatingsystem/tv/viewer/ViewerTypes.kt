package com.portoperatingsystem.tv.viewer

/**
 * Why a command could not be carried out (`view-session-failed`'s `code`). `OFFER_TIMEOUT` is a
 * `view-session-for-answer` whose ICE gathering did not finish; `ANSWER_REJECTED` is a `complete-viewing-with-answer`
 * that names no offered view waiting for an answer, or whose answer does not apply.
 */
internal enum class ViewFailure { OFFER_REJECTED, ANSWER_TIMEOUT, INVALID_LEASE, OFFER_TIMEOUT, ANSWER_REJECTED }

/** Why a view that had answered is over (`viewing-ended`'s `reason`). */
internal enum class ViewEnd {
    STOPPED_BY_USER,
    STOPPED_BY_REQUEST,
    SESSION_ENDED,
    CONNECTION_LOST,
    MAX_DURATION,
    REPLACED,

    /** An offered view whose answer did not arrive in time. */
    NO_ANSWER
}

/** The `viewing-state` the TV reports. */
internal enum class ViewerState { IDLE, CONNECTING, PLAYING }

/** What the viewer is doing now. [viewId] and [title] are null while [state] is [ViewerState.IDLE]. */
internal data class ViewerStatus(val state: ViewerState, val viewId: String?, val title: String?) {
    companion object {
        val IDLE = ViewerStatus(ViewerState.IDLE, null, null)
    }
}

/** The WebRTC peer of one view, as the state machine sees it: events come in through [PeerEvents]. */
internal interface ViewerPeer {
    /** Releases the connection, the decoders and the audio. Safe to call once, from the controller's thread. */
    fun close()
}

/** The peer of a view the TV offered: it takes the caller's answer and sends text on its data channels. */
internal interface OfferedPeer : ViewerPeer {
    /** Applies the caller's full answer; the outcome is [PeerEvents.answerApplied] or [PeerEvents.rejected]. */
    fun applyAnswer(sdp: String)

    /** Sends [data] as one text message on the open channel labelled [channel]; false without such a channel. */
    fun send(channel: String, data: String): Boolean
}

/** What a [ViewerPeer] reports. Called from any thread; the controller serializes them. */
internal interface PeerEvents {
    /** ICE gathering completed: the full answer, with every candidate. */
    fun answered(sdp: String)

    /** ICE gathering completed on an offered view: the full offer, with every candidate. */
    fun offered(sdp: String)

    /** The caller's answer was applied to an offered view. */
    fun answerApplied()

    /** The offer cannot be answered: it does not parse, or has nothing the viewer can receive. */
    fun rejected(message: String)

    /** The peer connection is connected. */
    fun connected()

    /** ICE or the peer connection failed. */
    fun failed()

    /** More media bytes arrived since the last call. */
    fun mediaFlowing()
}

/** Makes the peers of a view; the real one is [WebRtcViewerEngine]. */
internal interface ViewerEngine {
    /** Answers the caller's [offerSdp]. */
    fun open(offerSdp: String, events: PeerEvents): ViewerPeer

    /** Makes the offer for [request], which the caller answers later. */
    fun offer(request: OfferRequest, events: PeerEvents): OfferedPeer
}

/** Something that can be stopped. */
internal fun interface Cancellable {
    fun cancel()
}

/** Holds a message request open; [onEnded] runs when the server answers or the connection fails, not after cancel. */
internal fun interface HoldOpener {
    fun open(messageRequest: String, onEnded: () -> Unit): Cancellable
}

/** The TV's messages to Port OS for a view. Calls return at once; delivery is in order, off the caller's thread. */
internal interface ViewerOutbox {
    /** Posts the answer; [done] gets true once Port OS accepted it, false when it could not be delivered. */
    fun answer(commandId: String, viewId: String, sdp: String, done: (delivered: Boolean) -> Unit)

    /** Posts the offer the TV made; [done] gets true once Port OS accepted it. */
    fun offer(commandId: String, viewId: String, sdp: String, done: (delivered: Boolean) -> Unit)

    /** Tells Port OS that the caller's answer was applied. */
    fun accepted(commandId: String, viewId: String)

    fun failed(commandId: String, viewId: String, code: ViewFailure, message: String)

    fun ended(viewId: String, reason: ViewEnd)
}

/** What the controller asks of the rest of the app. */
internal interface ViewerEffects {
    /** Whether the TV may bring the viewer screen to the foreground from the background. */
    fun canShow(): Boolean

    /** A view answered: bring the viewer screen to the foreground. */
    fun show()

    /** The viewer's state changed: report it. */
    fun stateChanged()
}

/** Timings of a view; the defaults are the contract's, tests use them as they are on a virtual clock. */
internal data class ViewerTiming(
    val answerTimeoutMillis: Long = 5_000L,
    val noMediaMillis: Long = 15_000L,
    /** How long an offered view waits for the caller's answer: past the 30 s deadline the offer announced. */
    val callerAnswerMillis: Long = 35_000L
)
