package com.portoperatingsystem.tv.viewer

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ViewerFrameTest {
    private fun frame(
        payload: String,
        name: String = "view-session-with-offer",
        namespace: String = ViewerFrame.NAMESPACE,
        id: String = "cmd-1"
    ) = """
        {"header":{"namespace":"$namespace","name":"$name","version":"1.0","id":"$id"},
         "target":{"type":"ROUTE","value":"dev-1"},"payload":$payload}
    """.trimIndent()

    private val valid = """
        {"viewId":"view-1","offer":{"format":"SDP","value":"v=0\r\n"},"sessionLease":{"messageRequest":"req-1"}}
    """.trimIndent()

    private fun withOffer(offer: String) =
        """{"viewId":"view-1","offer":$offer,"sessionLease":{"messageRequest":"req-1"}}"""

    private fun rejected(payload: String): RejectedView {
        val parsed = ViewerFrame.parse(frame(payload))
        return assertIs<ViewerFrame.Rejected>(parsed).rejection
    }

    @Test
    fun aValidOfferIsParsedWithTheDefaultDuration() {
        val parsed = assertIs<ViewerFrame.View>(ViewerFrame.parse(frame(valid))).request

        assertEquals(
            ViewRequest("cmd-1", "view-1", "v=0\r\n", "req-1", title = null, maxDurationSeconds = 3600),
            parsed
        )
    }

    @Test
    fun aTitleAndADurationAreKept() {
        val payload = valid.dropLast(1) + ""","title":"Front door","maxDuration":90}"""

        val parsed = assertIs<ViewerFrame.View>(ViewerFrame.parse(frame(payload))).request

        assertEquals("Front door", parsed.title)
        assertEquals(90, parsed.maxDurationSeconds)
    }

    @Test
    fun theLimitsOfTheViewIdAndTheDurationAreAccepted() {
        val payload = valid.replace("view-1", "v".repeat(64)).dropLast(1) + ""","maxDuration":1}"""

        val parsed = assertIs<ViewerFrame.View>(ViewerFrame.parse(frame(payload))).request

        assertEquals(64, parsed.viewId.length)
        assertEquals(1, parsed.maxDurationSeconds)
    }

    @Test
    fun stopViewingCarriesTheViewId() {
        val parsed = ViewerFrame.parse(frame("""{"viewId":"view-1"}""", name = "stop-viewing"))

        assertEquals(ViewerFrame.Stop("view-1"), parsed)
    }

    @Test
    fun framesThatAreNotForTheViewerAreNotParsed() {
        assertNull(
            ViewerFrame.parse(frame(valid, namespace = "port1/systems/zero/capability-interfaces/generative-ui"))
        )
        assertNull(ViewerFrame.parse(frame(valid, name = "something-else")))
        assertNull(ViewerFrame.parse("not json"))
        assertNull(ViewerFrame.parse("[]"))
        assertNull(ViewerFrame.parse("""{"payload":{}}"""))
        assertNull(ViewerFrame.parse(frame("""{"viewId":7}""", name = "stop-viewing")))
        assertNull(ViewerFrame.parse(frame("{}", name = "stop-viewing")))
    }

    @Test
    fun anOfferWithoutACommandIdCannotBeAnsweredSoItIsNotParsed() {
        assertNull(ViewerFrame.parse(frame(valid, id = "")))
    }

    @Test
    fun aViewIdOutsideOneTo64CharactersIsRejected() {
        assertTrue(rejected(valid.replace("view-1", "")).message.contains("viewId"))
        assertTrue(rejected(valid.replace("view-1", "v".repeat(65))).message.contains("viewId"))
        assertTrue(rejected(valid.replace("\"viewId\":\"view-1\"", "\"viewId\":5")).message.contains("viewId"))
    }

    @Test
    fun aRejectionNamesTheCommandAndTheViewId() {
        val rejection = rejected(valid.replace("\"SDP\"", "\"JSEP\""))

        assertEquals("cmd-1", rejection.commandId)
        assertEquals("view-1", rejection.viewId)
    }

    @Test
    fun aRejectionWithoutAUsableViewIdUsesAPlaceholder() {
        assertEquals("unknown", rejected("{}").viewId)
        assertEquals(64, rejected(valid.replace("view-1", "v".repeat(70))).viewId.length)
    }

    @Test
    fun theOfferMustBeAnSdpString() {
        assertTrue(rejected("""{"viewId":"v","sessionLease":{"messageRequest":"r"}}""").message.contains("offer"))
        assertTrue(rejected(valid.replace("\"SDP\"", "\"JSEP\"")).message.contains("offer"))
        assertTrue(rejected(withOffer("""{"format":"SDP","value":""}""")).message.contains("offer.value"))
        assertTrue(rejected(withOffer("""{"format":"SDP","value":7}""")).message.contains("offer.value"))
    }

    @Test
    fun anOfferWithoutALeaseIsAcceptedAndHoldsNothing() {
        val unleased = valid.replace(",\"sessionLease\":{\"messageRequest\":\"req-1\"}", "")
        assertNull(assertIs<ViewerFrame.View>(ViewerFrame.parse(frame(unleased))).request.messageRequest)
    }

    @Test
    fun aSessionLeaseThatIsSentNeedsAMessageRequest() {
        assertTrue(rejected(valid.replace("{\"messageRequest\":\"req-1\"}", "{}")).message.contains("sessionLease"))
        assertTrue(rejected(valid.replace("{\"messageRequest\":\"req-1\"}", "7")).message.contains("sessionLease"))
        assertTrue(rejected(valid.replace("\"req-1\"", "\"\"")).message.contains("sessionLease"))
        assertTrue(rejected(valid.replace("\"req-1\"", "4")).message.contains("sessionLease"))
    }

    @Test
    fun theTitleMustBeAString() {
        assertTrue(rejected(valid.dropLast(1) + ""","title":5}""").message.contains("title"))
    }

    @Test
    fun theDurationMustBeAWholeNumberOfSecondsFromOneTo3600() {
        listOf("0", "3601", "-1", "1.5", "\"60\"", "null").forEach { duration ->
            val payload = valid.dropLast(1) + ""","maxDuration":$duration}"""
            assertTrue(rejected(payload).message.contains("maxDuration"), duration)
        }
    }

    private val offerPayload = """{"viewId":"view-1","dataChannels":[{"label":"session","id":0}]}"""

    private fun offerFrame(payload: String) = ViewerFrame.parse(frame(payload, name = "view-session-for-answer"))

    private fun offerRejection(payload: String) = assertIs<ViewerFrame.Rejected>(offerFrame(payload)).rejection

    @Test
    fun aViewSessionForAnswerIsParsedWithDefaults() {
        val parsed = assertIs<ViewerFrame.Offer>(offerFrame(offerPayload)).request

        assertEquals(
            OfferRequest("cmd-1", "view-1", listOf(DataChannelSpec("session", 0)), null, 3600),
            parsed
        )
    }

    @Test
    fun aViewSessionForAnswerMayHaveNoChannelsAndKeepsTitleAndDuration() {
        val parsed = assertIs<ViewerFrame.Offer>(
            offerFrame("""{"viewId":"v","title":"Avatar","maxDuration":30}""")
        ).request

        assertEquals(emptyList(), parsed.dataChannels)
        assertEquals("Avatar", parsed.title)
        assertEquals(30, parsed.maxDurationSeconds)
    }

    @Test
    fun aViewSessionForAnswerAcceptsFourChannelsAndTheIdLimits() {
        val channels = (0..3).joinToString(",") { """{"label":"c$it","id":${it * 341}}""" }

        val parsed = assertIs<ViewerFrame.Offer>(offerFrame("""{"viewId":"v","dataChannels":[$channels]}""")).request

        assertEquals(4, parsed.dataChannels.size)
        assertEquals(1023, parsed.dataChannels.last().id)
    }

    @Test
    fun aMalformedViewSessionForAnswerIsRejectedAsAnOfferRejected() {
        val bad = listOf(
            """{"dataChannels":[]}""",
            """{"viewId":"${"v".repeat(65)}"}""",
            """{"viewId":"v","dataChannels":"x"}""",
            """{"viewId":"v","dataChannels":[{"label":"","id":0}]}""",
            """{"viewId":"v","dataChannels":[{"label":"a","id":1024}]}""",
            """{"viewId":"v","dataChannels":[{"label":"a","id":-1}]}""",
            """{"viewId":"v","dataChannels":[{"label":"a"}]}""",
            """{"viewId":"v","dataChannels":[{"label":"a","id":0},{"label":"a","id":1}]}""",
            """{"viewId":"v","dataChannels":[{"label":"a","id":0},{"label":"b","id":0}]}""",
            (0..4).joinToString(",", """{"viewId":"v","dataChannels":[""", "]}") { """{"label":"c$it","id":$it}""" },
            """{"viewId":"v","title":5}""",
            """{"viewId":"v","maxDuration":0}""",
            """{"viewId":"v","maxDuration":3601}"""
        )

        bad.forEach {
            val rejection = offerRejection(it)
            assertEquals(ViewFailure.OFFER_REJECTED, rejection.code, it)
            assertEquals("cmd-1", rejection.commandId, it)
        }
        assertEquals("unknown", offerRejection("{}").viewId)
    }

    @Test
    fun aViewSessionForAnswerWithoutACommandIdIsNotParsed() {
        assertNull(ViewerFrame.parse(frame(offerPayload, name = "view-session-for-answer", id = "")))
    }

    private fun answerFrame(payload: String, id: String = "cmd-2") =
        ViewerFrame.parse(frame(payload, name = "complete-viewing-with-answer", id = id))

    @Test
    fun aCompleteViewingWithAnswerIsParsed() {
        val parsed = answerFrame("""{"viewId":"view-1","answer":{"format":"SDP","value":{"sdp":"v=0\r\n"}}}""")

        assertEquals(ViewerFrame.Answer("cmd-2", "view-1", "v=0\r\n"), parsed)
    }

    @Test
    fun aMalformedAnswerIsRejectedAsAnAnswerRejected() {
        val bad = listOf(
            """{"answer":{"format":"SDP","value":{"sdp":"v"}}}""",
            """{"viewId":"v"}""",
            """{"viewId":"v","answer":{"format":"JSEP","value":{"sdp":"v"}}}""",
            """{"viewId":"v","answer":{"format":"SDP","value":"v"}}""",
            """{"viewId":"v","answer":{"format":"SDP","value":{"sdp":""}}}"""
        )

        bad.forEach {
            val rejection = assertIs<ViewerFrame.Rejected>(answerFrame(it)).rejection
            assertEquals(ViewFailure.ANSWER_REJECTED, rejection.code, it)
            assertEquals("cmd-2", rejection.commandId, it)
        }
        assertNull(answerFrame("""{"viewId":"v"}""", id = ""))
    }

    private fun sendFrame(payload: String) = ViewerFrame.parse(frame(payload, name = "send-viewing-data", id = ""))

    @Test
    fun aSendViewingDataNeedsNoCommandId() {
        assertEquals(
            ViewerFrame.Send("view-1", "session", "{\"x\":1}"),
            sendFrame("""{"viewId":"view-1","channel":"session","data":"{\"x\":1}"}""")
        )
    }

    @Test
    fun aSendViewingDataIsDroppedWhenMalformedOrTooLong() {
        assertNull(sendFrame("""{"channel":"session","data":"x"}"""))
        assertNull(sendFrame("""{"viewId":"v","data":"x"}"""))
        assertNull(sendFrame("""{"viewId":"v","channel":"session"}"""))
        assertNull(sendFrame("""{"viewId":"v","channel":"session","data":5}"""))
        assertNull(sendFrame("""{"viewId":"v","channel":"session","data":"${"x".repeat(16_385)}"}"""))
        assertIs<ViewerFrame.Send>(sendFrame("""{"viewId":"v","channel":"session","data":"${"x".repeat(16_384)}"}"""))
    }
}
