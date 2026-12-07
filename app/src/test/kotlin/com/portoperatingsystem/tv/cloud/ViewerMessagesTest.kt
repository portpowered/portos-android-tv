package com.portoperatingsystem.tv.cloud

import com.portoperatingsystem.tv.viewer.ViewEnd
import com.portoperatingsystem.tv.viewer.ViewFailure
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class ViewerMessagesTest {
    // The header id is a fresh UUID per message; everything else is the design's exact shape.
    private fun withoutId(message: JsonObject): JsonObject {
        val header = message.getValue("header").jsonObject
        assertEquals(36, header.getValue("id").jsonPrimitive.content.length)
        return JsonObject(message + ("header" to JsonObject(header - "id")))
    }

    private fun json(text: String) = Json.parseToJsonElement(text).jsonObject

    @Test
    fun theAnswerIsAnRtcViewerMessageCorrelatedWithTheCommand() {
        val message = Messages.viewingAnswerGenerated("dev-1", "cmd-1", "view-1", "v=0\r\n")

        assertEquals(
            json(
                """
                {"header":{"namespace":"port1/systems/zero/capability-interfaces/rtc-viewer",
                           "name":"viewing-answer-generated","version":"1.0"},
                 "target":{"type":"ROUTE","value":"dev-1"},
                 "context":{"correlationToken":"cmd-1"},
                 "payload":{"viewId":"view-1","answer":{"format":"SDP","value":{"sdp":"v=0\r\n"}}}}
                """.trimIndent()
            ),
            withoutId(message)
        )
    }

    @Test
    fun theOfferIsAnRtcViewerMessageCorrelatedWithTheCommand() {
        val message = Messages.viewingOfferGenerated("dev-1", "cmd-1", "view-1", "v=0\r\n")

        assertEquals(
            json(
                """
                {"header":{"namespace":"port1/systems/zero/capability-interfaces/rtc-viewer",
                           "name":"viewing-offer-generated","version":"1.0"},
                 "target":{"type":"ROUTE","value":"dev-1"},
                 "context":{"correlationToken":"cmd-1"},
                 "payload":{"viewId":"view-1","offer":{"format":"SDP","value":"v=0\r\n"}}}
                """.trimIndent()
            ),
            withoutId(message)
        )
    }

    @Test
    fun theAcceptanceNamesTheViewAndIsCorrelatedWithTheAnswerCommand() {
        val message = Messages.viewingAnswerAccepted("dev-1", "cmd-2", "view-1")

        assertEquals(
            json(
                """
                {"header":{"namespace":"port1/systems/zero/capability-interfaces/rtc-viewer",
                           "name":"viewing-answer-accepted","version":"1.0"},
                 "target":{"type":"ROUTE","value":"dev-1"},
                 "context":{"correlationToken":"cmd-2"},
                 "payload":{"viewId":"view-1"}}
                """.trimIndent()
            ),
            withoutId(message)
        )
    }

    @Test
    fun theNewFailureCodesAreSentInTheFailureMessage() {
        val message = Messages.viewSessionFailed("dev-1", "cmd-3", "view-1", ViewFailure.ANSWER_REJECTED, "no view")

        assertEquals(
            "ANSWER_REJECTED",
            message.getValue("payload").jsonObject.getValue("code").jsonPrimitive.content
        )
    }

    @Test
    fun theFailureIsAnAndroidTvMessageCorrelatedWithTheCommand() {
        val message = Messages.viewSessionFailed("dev-1", "cmd-1", "view-1", ViewFailure.ANSWER_TIMEOUT, "too slow")

        assertEquals(
            json(
                """
                {"header":{"namespace":"port1/systems/zero/plugins/android-tv",
                           "name":"view-session-failed","version":"1.0"},
                 "target":{"type":"ROUTE","value":"dev-1"},
                 "context":{"correlationToken":"cmd-1"},
                 "payload":{"viewId":"view-1","code":"ANSWER_TIMEOUT","message":"too slow"}}
                """.trimIndent()
            ),
            withoutId(message)
        )
    }

    @Test
    fun aFailureMessageIsCutTo256Characters() {
        val message = Messages.viewSessionFailed("d", "c", "v", ViewFailure.OFFER_REJECTED, "x".repeat(300))

        val text = message.getValue("payload").jsonObject.getValue("message").jsonPrimitive.content
        assertEquals(256, text.length)
    }

    @Test
    fun theEndIsAnRtcViewerEventWithNoCorrelation() {
        val message = Messages.viewingEnded("dev-1", "view-1", ViewEnd.SESSION_ENDED)

        assertNull(message["context"])
        assertEquals(
            json(
                """
                {"header":{"namespace":"port1/systems/zero/capability-interfaces/rtc-viewer",
                           "name":"viewing-ended","version":"1.0"},
                 "target":{"type":"ROUTE","value":"dev-1"},
                 "payload":{"viewId":"view-1","reason":"SESSION_ENDED"}}
                """.trimIndent()
            ),
            withoutId(message)
        )
    }

    @Test
    fun everyEndReasonAndFailureCodeIsTheContractsSpelling() {
        assertEquals(
            listOf(
                "STOPPED_BY_USER",
                "STOPPED_BY_REQUEST",
                "SESSION_ENDED",
                "CONNECTION_LOST",
                "MAX_DURATION",
                "REPLACED",
                "NO_ANSWER"
            ),
            ViewEnd.entries.map { it.name }
        )
        assertEquals(
            listOf("OFFER_REJECTED", "ANSWER_TIMEOUT", "INVALID_LEASE", "OFFER_TIMEOUT", "ANSWER_REJECTED"),
            ViewFailure.entries.map { it.name }
        )
    }
}
