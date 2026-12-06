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
}
