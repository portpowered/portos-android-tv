package com.portoperatingsystem.tv.viewer

import com.portoperatingsystem.tv.viewer.ViewerFrame.Answer
import com.portoperatingsystem.tv.viewer.ViewerFrame.Companion.DEFAULT_MAX_DURATION_SECONDS
import com.portoperatingsystem.tv.viewer.ViewerFrame.Companion.MAX_VIEW_ID
import com.portoperatingsystem.tv.viewer.ViewerFrame.Companion.UNKNOWN_VIEW_ID
import com.portoperatingsystem.tv.viewer.ViewerFrame.Offer
import com.portoperatingsystem.tv.viewer.ViewerFrame.Rejected
import com.portoperatingsystem.tv.viewer.ViewerFrame.Send
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * Parses the frames of an offered view: `view-session-for-answer`, `complete-viewing-with-answer` and
 * `send-viewing-data`.
 */
internal object OfferFrames {
    private const val MAX_DATA_CHANNELS = 4
    private const val MAX_CHANNEL_ID = 1023
    private const val MAX_SEND_CHARS = 16_384

    fun send(payload: JsonObject): ViewerFrame? {
        val viewId = payload["viewId"].string()
        val channel = payload["channel"].string()
        val data = payload["data"].string()
        val valid = viewId != null && channel != null && data != null && data.length <= MAX_SEND_CHARS
        return if (valid) Send(checkNotNull(viewId), checkNotNull(channel), checkNotNull(data)) else null
    }

    fun offer(commandId: String?, payload: JsonObject): ViewerFrame? {
        if (commandId.isNullOrEmpty()) return null
        val viewId = payload["viewId"].string()
        val channels = channels(payload["dataChannels"])
        val reason = offerProblem(payload, viewId, channels)
        return if (reason == null) {
            Offer(
                OfferRequest(
                    commandId = commandId,
                    viewId = checkNotNull(viewId),
                    dataChannels = checkNotNull(channels),
                    title = payload["title"].string(),
                    maxDurationSeconds = payload["maxDuration"].int() ?: DEFAULT_MAX_DURATION_SECONDS
                )
            )
        } else {
            Rejected(RejectedView(commandId, viewId?.take(MAX_VIEW_ID) ?: UNKNOWN_VIEW_ID, reason))
        }
    }

    fun answer(commandId: String?, payload: JsonObject): ViewerFrame? {
        if (commandId.isNullOrEmpty()) return null
        val viewId = payload["viewId"].string()
        val answer = payload["answer"] as? JsonObject
        val sdp = ((answer?.get("value") as? JsonObject)?.get("sdp")).string()
        val reason = when {
            viewId == null || viewId.length !in 1..MAX_VIEW_ID -> "viewId must be 1 to $MAX_VIEW_ID characters"
            answer == null || answer["format"].string() != "SDP" -> "answer must be an SDP answer"
            sdp.isNullOrEmpty() -> "answer.value.sdp must be the SDP text"
            else -> null
        }
        return if (reason == null) {
            Answer(commandId, checkNotNull(viewId), checkNotNull(sdp))
        } else {
            val shown = viewId?.take(MAX_VIEW_ID) ?: UNKNOWN_VIEW_ID
            Rejected(RejectedView(commandId, shown, reason, ViewFailure.ANSWER_REJECTED))
        }
    }

    // Null when dataChannels is present but malformed; empty when absent.
    private fun channels(element: JsonElement?): List<DataChannelSpec>? {
        if (element == null) return emptyList()
        val entries = (element as? JsonArray) ?: return null
        val specs = entries.map { entry ->
            val item = entry as? JsonObject ?: return null
            val label = item["label"].string()
            val id = item["id"].int()
            if (label == null || id == null) return null
            DataChannelSpec(label, id)
        }
        return specs
    }

    private fun offerProblem(payload: JsonObject, viewId: String?, channels: List<DataChannelSpec>?): String? {
        val maxDuration = payload["maxDuration"]
        return when {
            viewId == null || viewId.length !in 1..MAX_VIEW_ID -> "viewId must be 1 to $MAX_VIEW_ID characters"
            channels == null || channels.size > MAX_DATA_CHANNELS || !channels.valid() ->
                "dataChannels must be at most $MAX_DATA_CHANNELS unique {label, id} entries"
            "title" in payload && payload["title"].string() == null -> "title must be a string"
            maxDuration != null && maxDuration.int()?.let { it in 1..DEFAULT_MAX_DURATION_SECONDS } != true ->
                "maxDuration must be 1 to $DEFAULT_MAX_DURATION_SECONDS seconds"
            else -> null
        }
    }

    private fun List<DataChannelSpec>.valid(): Boolean = all {
        it.label.length in 1..MAX_VIEW_ID && it.id in 0..MAX_CHANNEL_ID
    } &&
        map { it.label }.toSet().size == size &&
        map { it.id }.toSet().size == size
}
