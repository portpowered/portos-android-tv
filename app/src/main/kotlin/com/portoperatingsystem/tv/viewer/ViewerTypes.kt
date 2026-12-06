package com.portoperatingsystem.tv.viewer

/** Why a `view-session-with-offer` could not be answered (`view-session-failed`'s `code`). */
internal enum class ViewFailure { OFFER_REJECTED, ANSWER_TIMEOUT, INVALID_LEASE }

/** Why a view that had answered is over (`viewing-ended`'s `reason`). */
internal enum class ViewEnd {
    STOPPED_BY_USER,
    STOPPED_BY_REQUEST,
    SESSION_ENDED,
    CONNECTION_LOST,
    MAX_DURATION,
    REPLACED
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

/** What a [ViewerPeer] reports. Called from any thread; the controller serializes them. */
internal interface PeerEvents {
    /** ICE gathering completed: the full answer, with every candidate. */
    fun answered(sdp: String)

    /** The offer cannot be answered: it does not parse, or has nothing the viewer can receive. */
    fun rejected(message: String)

    /** The peer connection is connected. */
    fun connected()

    /** ICE or the peer connection failed. */
    fun failed()

    /** More media bytes arrived since the last call. */
    fun mediaFlowing()
}

/** Makes the peer for an offer; the real one is [WebRtcViewerEngine]. */
internal fun interface ViewerEngine {
    fun open(offerSdp: String, events: PeerEvents): ViewerPeer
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
internal data class ViewerTiming(val answerTimeoutMillis: Long = 5_000L, val noMediaMillis: Long = 15_000L)
