package com.portoperatingsystem.tv.viewer

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** The label of the data channel a peer opens to learn when the TV draws its video (from 0.13.0). */
internal const val PLAYOUT_CHANNEL = "playout"

/** One entry of a WebRTC stats report: its `type` and its members, as the library gives them. */
internal data class StatsEntry(val type: String, val members: Map<String, Any?>)

/**
 * The members of the inbound video stats a playout report carries. `estimatedPlayoutTimestamp` is the sender's NTP
 * time, in milliseconds, of the frame on screen now; the TV can only know it once the sender's RTCP sender reports
 * have arrived. The others say where the delay goes (jitter buffer, decoding).
 */
private val PLAYOUT_MEMBERS = listOf(
    "estimatedPlayoutTimestamp",
    "jitterBufferDelay",
    "jitterBufferTargetDelay",
    "jitterBufferEmittedCount",
    "totalDecodeTime",
    "totalProcessingDelay",
    "framesReceived",
    "framesDecoded",
    "framesDropped"
)

/**
 * A playout report, `{"type": "playout", "tvMs", ...}`, from one getStats call: [tvMs] is the TV's wall clock when
 * the stats were read, and every number of [PLAYOUT_MEMBERS] the inbound video entry has. Null when there is no
 * inbound video yet.
 */
internal fun playoutReport(entries: Iterable<StatsEntry>, tvMs: Long): String? {
    val video = entries.firstOrNull { it.type == "inbound-rtp" && it.members["kind"] == "video" } ?: return null
    return buildJsonObject {
        put("type", "playout")
        put("tvMs", tvMs)
        PLAYOUT_MEMBERS.forEach { name -> (video.members[name] as? Number)?.let { put(name, it) } }
    }.toString()
}

/**
 * The answer to a ping on the playout channel: `{"ping": n}` gets `{"type": "pong", "pong": n, "tvMs"}`, `n` echoed
 * as sent, so the peer can time the round trip. Null for anything else.
 */
internal fun pongFor(message: String, tvMs: Long): String? {
    val parsed = try {
        Json.parseToJsonElement(message)
    } catch (_: SerializationException) {
        return null
    }
    val ping = ((parsed as? JsonObject)?.get("ping") as? JsonPrimitive)?.takeUnless { it.isString } ?: return null
    return buildJsonObject {
        put("type", "pong")
        put("pong", ping)
        put("tvMs", tvMs)
    }.toString()
}
