package com.portoperatingsystem.tv.cloud

import com.portoperatingsystem.tv.auth.Session
import com.portoperatingsystem.tv.viewer.ViewEnd
import com.portoperatingsystem.tv.viewer.ViewFailure
import java.util.UUID
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** The design's message shape for what the TV pushes to `POST /messages`. */
internal object Messages {
    const val ANDROID_TV_NAMESPACE = "port1/systems/zero/plugins/android-tv"
    const val GENERATIVE_UI_NAMESPACE = "port1/systems/zero/capability-interfaces/generative-ui"
    const val RTC_VIEWER_NAMESPACE = "port1/systems/zero/capability-interfaces/rtc-viewer"
    private const val VERSION = "1.0"
    private const val MAX_FAILURE_MESSAGE = 256

    /** A state report or capability registration; [payload] is the report claims (no `iat`/`jti`). */
    fun reportState(deviceId: String, payload: JsonObject): JsonObject =
        message(ANDROID_TV_NAMESPACE, "report-state", deviceId, payload, correlationToken = null)

    /** The reply to a `get-surface`: the request's [correlationToken] rides in `context`. */
    fun getSurfaceResponse(deviceId: String, correlationToken: String, payload: JsonObject): JsonObject =
        message(GENERATIVE_UI_NAMESPACE, "get-surface-response", deviceId, payload, correlationToken)

    /** The reply to a `view-session-with-offer`: the TV's [sdp] answer, correlated by the command's id. */
    fun viewingAnswerGenerated(deviceId: String, commandId: String, viewId: String, sdp: String): JsonObject = message(
        RTC_VIEWER_NAMESPACE,
        "viewing-answer-generated",
        deviceId,
        buildJsonObject {
            put("viewId", viewId)
            put(
                "answer",
                buildJsonObject {
                    put("format", "SDP")
                    put("value", buildJsonObject { put("sdp", sdp) })
                }
            )
        },
        commandId
    )

    /** The reply to a `view-session-for-answer`: the offer the TV made, with every candidate in [sdp]. */
    fun viewingOfferGenerated(deviceId: String, commandId: String, viewId: String, sdp: String): JsonObject = message(
        RTC_VIEWER_NAMESPACE,
        "viewing-offer-generated",
        deviceId,
        buildJsonObject {
            put("viewId", viewId)
            put(
                "offer",
                buildJsonObject {
                    put("format", "SDP")
                    put("value", sdp)
                }
            )
        },
        commandId
    )

    /** The reply to a `complete-viewing-with-answer`: the TV applied the answer. */
    fun viewingAnswerAccepted(deviceId: String, commandId: String, viewId: String): JsonObject = message(
        RTC_VIEWER_NAMESPACE,
        "viewing-answer-accepted",
        deviceId,
        buildJsonObject { put("viewId", viewId) },
        commandId
    )

    /** The failure reply to a view command; [message] is cut to the 256 characters the plugin takes. */
    fun viewSessionFailed(
        deviceId: String,
        commandId: String,
        viewId: String,
        code: ViewFailure,
        message: String
    ): JsonObject = message(
        ANDROID_TV_NAMESPACE,
        "view-session-failed",
        deviceId,
        buildJsonObject {
            put("viewId", viewId)
            put("code", code.name)
            put("message", message.take(MAX_FAILURE_MESSAGE))
        },
        commandId
    )

    /** The event that a view which had answered is over; it correlates with no command. */
    fun viewingEnded(deviceId: String, viewId: String, reason: ViewEnd): JsonObject = message(
        RTC_VIEWER_NAMESPACE,
        "viewing-ended",
        deviceId,
        buildJsonObject {
            put("viewId", viewId)
            put("reason", reason.name)
        },
        correlationToken = null
    )

    private fun message(
        namespace: String,
        name: String,
        deviceId: String,
        payload: JsonObject,
        correlationToken: String?
    ): JsonObject = buildJsonObject {
        put(
            "header",
            buildJsonObject {
                put("namespace", namespace)
                put("name", name)
                put("version", VERSION)
                put("id", UUID.randomUUID().toString())
            }
        )
        put(
            "target",
            buildJsonObject {
                put("type", "ROUTE")
                put("value", deviceId)
            }
        )
        correlationToken?.let { put("context", buildJsonObject { put("correlationToken", it) }) }
        put("payload", payload)
    }
}

/** Pushes the TV's messages to Port OS with the session's access token. */
internal class MessageSender(
    private val client: PortOsClient,
    private val session: Session,
    private val deviceId: () -> String
) {
    /** Pushes a state report (or the capability registration it carries). */
    fun reportState(payload: JsonObject) = post(Messages.reportState(deviceId(), payload))

    /** Answers a `get-surface`. */
    fun replyToGetSurface(correlationToken: String, payload: JsonObject) =
        post(Messages.getSurfaceResponse(deviceId(), correlationToken, payload))

    /** Answers a `view-session-with-offer`. */
    fun viewingAnswerGenerated(commandId: String, viewId: String, sdp: String) =
        post(Messages.viewingAnswerGenerated(deviceId(), commandId, viewId, sdp))

    /** Answers a `view-session-for-answer` with the TV's offer. */
    fun viewingOfferGenerated(commandId: String, viewId: String, sdp: String) =
        post(Messages.viewingOfferGenerated(deviceId(), commandId, viewId, sdp))

    /** Answers a `complete-viewing-with-answer`: the answer was applied. */
    fun viewingAnswerAccepted(commandId: String, viewId: String) =
        post(Messages.viewingAnswerAccepted(deviceId(), commandId, viewId))

    /** Tells Port OS that a view command could not be carried out. */
    fun viewSessionFailed(commandId: String, viewId: String, code: ViewFailure, message: String) =
        post(Messages.viewSessionFailed(deviceId(), commandId, viewId, code, message))

    /** Tells Port OS that a view that had answered has ended. */
    fun viewingEnded(viewId: String, reason: ViewEnd) = post(Messages.viewingEnded(deviceId(), viewId, reason))

    // A retry of one message reuses its Idempotency-Key, so the server delivers it once.
    private fun post(message: JsonObject) {
        val key = UUID.randomUUID().toString()
        try {
            client.postMessage(session.accessToken(), message, key)
        } catch (error: PortOsException) {
            if (!error.retryable) throw error
            client.postMessage(session.accessToken(), message, key)
        }
    }
}
