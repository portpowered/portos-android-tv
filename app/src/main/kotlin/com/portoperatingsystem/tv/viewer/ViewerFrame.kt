package com.portoperatingsystem.tv.viewer

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull

/** What a `view-session-with-offer` asks of the TV. */
internal data class ViewRequest(
    /** The command's `header.id`: the correlation token of the reply. */
    val commandId: String,
    val viewId: String,
    val offerSdp: String,
    /**
     * The id of the message request the TV holds while it plays, from the offer's `sessionLease`. Null when the
     * offer comes from a peer that is not a Port OS shared session: nothing is held, and the view lasts until
     * `stop-viewing`, `maxDuration`, the user or a lost connection ends it.
     */
    val messageRequest: String?,
    val title: String?,
    val maxDurationSeconds: Int
)

/** A data channel the TV opens (negotiated, ordered) for an offered view. */
internal data class DataChannelSpec(val label: String, val id: Int)

/** What a `view-session-for-answer` asks of the TV: it makes the offer. */
internal data class OfferRequest(
    /** The command's `header.id`: the correlation token of the offer reply. */
    val commandId: String,
    val viewId: String,
    val dataChannels: List<DataChannelSpec>,
    val title: String?,
    val maxDurationSeconds: Int
)

/**
 * A command whose payload is malformed: it is answered with `view-session-failed` and [code] (`OFFER_REJECTED`, or
 * `ANSWER_REJECTED` for a `complete-viewing-with-answer`).
 */
internal data class RejectedView(
    val commandId: String,
    val viewId: String,
    val message: String,
    val code: ViewFailure = ViewFailure.OFFER_REJECTED
)

/** A gateway frame of the `rtc-viewer` namespace. */
internal sealed interface ViewerFrame {
    data class View(val request: ViewRequest) : ViewerFrame

    data class Rejected(val rejection: RejectedView) : ViewerFrame

    data class Stop(val viewId: String) : ViewerFrame

    data class Offer(val request: OfferRequest) : ViewerFrame

    /** A `complete-viewing-with-answer`: [sdp] is the caller's full answer. */
    data class Answer(val commandId: String, val viewId: String, val sdp: String) : ViewerFrame

    /** A `send-viewing-data`: [data] goes out as one text message on the view's channel labelled [channel]. */
    data class Send(val viewId: String, val channel: String, val data: String) : ViewerFrame

    companion object {
        const val NAMESPACE = "port1/systems/zero/capability-interfaces/rtc-viewer"
        const val MAX_VIEW_ID = 64
        const val DEFAULT_MAX_DURATION_SECONDS = 3600
        internal const val UNKNOWN_VIEW_ID = "unknown"
        private const val VIEW = "view-session-with-offer"
        private const val OFFER = "view-session-for-answer"
        private const val ANSWER = "complete-viewing-with-answer"
        private const val SEND = "send-viewing-data"
        private const val STOP = "stop-viewing"

        /**
         * Parses a text frame. Null when it is not a command of the `rtc-viewer` namespace this app handles (another
         * namespace, another name, no JSON, no header, a `stop-viewing` or `send-viewing-data` without a view id, or a
         * command that needs a reply but has no command id to answer with: stopping a view that is not playing
         * succeeds and sending is fire-and-forget, so there is nothing to answer).
         */
        fun parse(text: String): ViewerFrame? {
            val root = try {
                Json.parseToJsonElement(text) as? JsonObject
            } catch (_: SerializationException) {
                null
            }
            val header = root?.get("header") as? JsonObject ?: return null
            val name = header["name"].string()
            if (header["namespace"].string() != NAMESPACE) return null
            val payload = root["payload"] as? JsonObject ?: JsonObject(emptyMap())
            val id = header["id"].string()
            return when (name) {
                STOP -> stop(payload)
                SEND -> OfferFrames.send(payload)
                VIEW -> view(id, payload)
                OFFER -> OfferFrames.offer(id, payload)
                ANSWER -> OfferFrames.answer(id, payload)
                else -> null
            }
        }

        private fun stop(payload: JsonObject): ViewerFrame? = payload["viewId"].string()?.let(ViewerFrame::Stop)

        private fun view(commandId: String?, payload: JsonObject): ViewerFrame? {
            // Without the command id there is no correlation token to answer with.
            if (commandId.isNullOrEmpty()) return null
            val viewId = payload["viewId"].string()
            val reason = problem(payload, viewId)
            return if (reason == null) {
                View(request(commandId, payload, checkNotNull(viewId)))
            } else {
                Rejected(RejectedView(commandId, viewId?.take(MAX_VIEW_ID) ?: UNKNOWN_VIEW_ID, reason))
            }
        }

        private fun request(commandId: String, payload: JsonObject, viewId: String) = ViewRequest(
            commandId = commandId,
            viewId = viewId,
            offerSdp = checkNotNull((payload["offer"] as JsonObject)["value"].string()),
            messageRequest = (payload["sessionLease"] as? JsonObject)?.get("messageRequest").string(),
            title = payload["title"].string(),
            maxDurationSeconds = payload["maxDuration"].int() ?: DEFAULT_MAX_DURATION_SECONDS
        )

        /** What is wrong with the payload, or null when it is valid. */
        @Suppress("CyclomaticComplexMethod") // One check per documented payload rule, in the design's order.
        private fun problem(payload: JsonObject, viewId: String?): String? {
            val offer = payload["offer"] as? JsonObject
            val lease = payload["sessionLease"] as? JsonObject
            val maxDuration = payload["maxDuration"]
            return when {
                viewId == null || viewId.length !in 1..MAX_VIEW_ID -> "viewId must be 1 to $MAX_VIEW_ID characters"
                offer == null || offer["format"].string() != "SDP" -> "offer must be an SDP offer"
                offer["value"].string().isNullOrEmpty() -> "offer.value must be the SDP text"
                "sessionLease" in payload && (lease == null || lease["messageRequest"].string().isNullOrEmpty()) ->
                    "sessionLease.messageRequest is required when sessionLease is sent"
                "title" in payload && payload["title"].string() == null -> "title must be a string"
                maxDuration != null && maxDuration.int()?.let { it in 1..DEFAULT_MAX_DURATION_SECONDS } != true ->
                    "maxDuration must be 1 to $DEFAULT_MAX_DURATION_SECONDS seconds"
                else -> null
            }
        }
    }
}

internal fun JsonElement?.string(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.content

internal fun JsonElement?.int(): Int? = (this as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull
