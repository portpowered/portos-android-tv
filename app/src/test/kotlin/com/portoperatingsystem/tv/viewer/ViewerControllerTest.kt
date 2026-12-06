package com.portoperatingsystem.tv.viewer

import android.app.Application
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

private class FakePeer : ViewerPeer {
    var closed = false

    override fun close() {
        closed = true
    }
}

private class FakeEngine : ViewerEngine {
    val peers = mutableListOf<FakePeer>()
    val events = mutableListOf<PeerEvents>()
    val offers = mutableListOf<String>()

    override fun open(offerSdp: String, events: PeerEvents): ViewerPeer {
        offers += offerSdp
        this.events += events
        return FakePeer().also { peers += it }
    }
}

private class FakeOutbox : ViewerOutbox {
    val sent = mutableListOf<String>()
    var delivers = true

    override fun answer(commandId: String, viewId: String, sdp: String, done: (delivered: Boolean) -> Unit) {
        sent += "answer $commandId $viewId $sdp"
        done(delivers)
    }

    override fun failed(commandId: String, viewId: String, code: ViewFailure, message: String) {
        sent += "failed $commandId $viewId $code $message"
    }

    override fun ended(viewId: String, reason: ViewEnd) {
        sent += "ended $viewId $reason"
    }
}

private class FakeHolds : HoldOpener {
    class Hold(val messageRequest: String, val onEnded: () -> Unit) : Cancellable {
        var cancelled = false

        override fun cancel() {
            cancelled = true
        }
    }

    val holds = mutableListOf<Hold>()

    override fun open(messageRequest: String, onEnded: () -> Unit): Cancellable =
        Hold(messageRequest, onEnded).also { holds += it }
}

private class FakeEffects : ViewerEffects {
    var allowed = true
    var shown = 0
    var changes = 0

    override fun canShow() = allowed

    override fun show() {
        shown++
    }

    override fun stateChanged() {
        changes++
    }
}

// Robolectric supplies android.util.Log, which the controller writes to when it drops a view.
@Config(application = Application::class)
@RunWith(RobolectricTestRunner::class)
@OptIn(ExperimentalCoroutinesApi::class)
class ViewerControllerTest {
    private val engine = FakeEngine()
    private val outbox = FakeOutbox()
    private val holds = FakeHolds()
    private val effects = FakeEffects()

    private fun TestScope.controller() =
        ViewerController(CoroutineScope(StandardTestDispatcher(testScheduler)), engine, outbox, holds, effects)

    private fun request(
        viewId: String = "view-1",
        commandId: String = "cmd-1",
        maxDurationSeconds: Int = 3600,
        title: String? = null
    ) = ViewerFrame.View(ViewRequest(commandId, viewId, "offer-$viewId", "req-$viewId", title, maxDurationSeconds))

    private fun TestScope.answered(
        controller: ViewerController,
        frame: ViewerFrame.View = request(),
        index: Int = engine.events.size
    ) {
        controller.receive(frame)
        runCurrent()
        engine.events[index].answered("answer-${frame.request.viewId}")
        runCurrent()
    }

    @Test
    fun anOfferStartsAViewThatConnects() = runTest {
        val viewer = controller()

        viewer.receive(request(title = "Front door"))
        runCurrent()

        assertEquals(listOf("offer-view-1"), engine.offers)
        assertEquals(ViewerStatus(ViewerState.CONNECTING, "view-1", "Front door"), viewer.status.value)
        assertEquals(1, effects.changes)
        assertTrue(outbox.sent.isEmpty())
    }

    @Test
    fun theAnswerIsPostedWithTheCommandIdThenTheHoldOpensOnTheLease() = runTest {
        val viewer = controller()

        answered(viewer)

        assertEquals(listOf("answer cmd-1 view-1 answer-view-1"), outbox.sent)
        assertEquals(1, effects.shown)
        assertEquals(listOf("req-view-1"), holds.holds.map { it.messageRequest })
        assertEquals(ViewerState.CONNECTING, viewer.status.value.state)
    }

    @Test
    fun anOfferWithoutALeaseHoldsNothingAndPlaysUntilStopped() = runTest {
        val viewer = controller()
        val unleased = request().let { it.copy(request = it.request.copy(messageRequest = null)) }

        answered(viewer, unleased)
        engine.events[0].connected()
        engine.events[0].mediaFlowing()
        runCurrent()

        assertTrue(holds.holds.isEmpty())
        assertEquals(ViewerState.PLAYING, viewer.status.value.state)
        viewer.receive(ViewerFrame.Stop("view-1"))
        runCurrent()
        assertEquals(ViewerStatus.IDLE, viewer.status.value)
    }

    @Test
    fun mediaMakesTheViewPlayingAndAReportIsAskedFor() = runTest {
        val viewer = controller()
        answered(viewer)
        engine.events[0].connected()
        engine.events[0].mediaFlowing()
        runCurrent()

        assertEquals(ViewerStatus(ViewerState.PLAYING, "view-1", null), viewer.status.value)
        assertEquals(2, effects.changes)
    }

    @Test
    fun aNewViewReplacesTheCurrentOneWithoutPassingThroughIdle() = runTest {
        val viewer = controller()
        answered(viewer)
        val seen = mutableListOf<ViewerState>()
        val before = effects.changes

        answered(viewer, request(viewId = "view-2", commandId = "cmd-2"))
        seen += viewer.status.value.state

        assertEquals(listOf(ViewerState.CONNECTING), seen)
        assertEquals("view-2", viewer.status.value.viewId)
        assertEquals(before + 1, effects.changes)
        assertEquals(
            listOf(
                "answer cmd-1 view-1 answer-view-1",
                "ended view-1 REPLACED",
                "answer cmd-2 view-2 answer-view-2"
            ),
            outbox.sent
        )
        assertTrue(engine.peers[0].closed)
        assertTrue(holds.holds[0].cancelled)
        assertFalse(engine.peers[1].closed)
    }

    @Test
    fun aViewReplacedBeforeItAnsweredIsFailedNotEnded() = runTest {
        val viewer = controller()
        viewer.receive(request())
        runCurrent()

        viewer.receive(request(viewId = "view-2", commandId = "cmd-2"))
        runCurrent()

        assertEquals(1, outbox.sent.size)
        assertTrue(outbox.sent[0].startsWith("failed cmd-1 view-1 OFFER_REJECTED"))
        assertTrue(engine.peers[0].closed)
    }

    @Test
    fun stopViewingEndsTheCurrentViewAndUnknownViewIdsAreIgnored() = runTest {
        val viewer = controller()
        answered(viewer)

        viewer.receive(ViewerFrame.Stop("another"))
        runCurrent()
        assertEquals(ViewerState.CONNECTING, viewer.status.value.state)

        viewer.receive(ViewerFrame.Stop("view-1"))
        runCurrent()

        assertEquals(ViewerStatus.IDLE, viewer.status.value)
        assertEquals("ended view-1 STOPPED_BY_REQUEST", outbox.sent.last())
        assertTrue(engine.peers[0].closed)
        assertTrue(holds.holds[0].cancelled)
    }

    @Test
    fun stoppingWhenNothingPlaysDoesNothing() = runTest {
        val viewer = controller()

        viewer.receive(ViewerFrame.Stop("view-1"))
        viewer.userLeft()
        runCurrent()

        assertTrue(outbox.sent.isEmpty())
        assertEquals(0, effects.changes)
    }

    @Test
    fun leavingTheScreenEndsTheViewAsStoppedByTheUser() = runTest {
        val viewer = controller()
        answered(viewer)

        viewer.userLeft()
        runCurrent()

        assertEquals("ended view-1 STOPPED_BY_USER", outbox.sent.last())
        assertEquals(ViewerStatus.IDLE, viewer.status.value)
    }

    @Test
    fun theViewEndsWhenItsMaxDurationPasses() = runTest {
        val viewer = controller()
        answered(viewer, request(maxDurationSeconds = 10))

        advanceTimeBy(9_999)
        runCurrent()
        assertEquals(ViewerState.CONNECTING, viewer.status.value.state)

        advanceTimeBy(1)
        runCurrent()

        assertEquals("ended view-1 MAX_DURATION", outbox.sent.last())
        assertEquals(ViewerStatus.IDLE, viewer.status.value)
    }

    @Test
    fun theViewEndsWhenTheHoldReturns() = runTest {
        val viewer = controller()
        answered(viewer)

        holds.holds[0].onEnded()
        runCurrent()

        assertEquals("ended view-1 SESSION_ENDED", outbox.sent.last())
        assertEquals(ViewerStatus.IDLE, viewer.status.value)
        assertTrue(engine.peers[0].closed)
    }

    @Test
    fun aHoldThatReturnsAfterAReplacementDoesNotEndTheNewView() = runTest {
        val viewer = controller()
        answered(viewer)
        answered(viewer, request(viewId = "view-2", commandId = "cmd-2"))

        holds.holds[0].onEnded()
        runCurrent()

        assertEquals("view-2", viewer.status.value.viewId)
        assertFalse(outbox.sent.any { it.startsWith("ended view-2") })
    }

    @Test
    fun anUnansweredOfferFailsWithAnswerTimeoutAfterFiveSeconds() = runTest {
        val viewer = controller()
        viewer.receive(request())
        runCurrent()

        advanceTimeBy(4_999)
        runCurrent()
        assertTrue(outbox.sent.isEmpty())

        advanceTimeBy(1)
        runCurrent()

        assertEquals(1, outbox.sent.size)
        assertTrue(outbox.sent[0].startsWith("failed cmd-1 view-1 ANSWER_TIMEOUT"))
        assertEquals(ViewerStatus.IDLE, viewer.status.value)
        assertTrue(engine.peers[0].closed)
        assertEquals(0, effects.shown)
    }

    @Test
    fun anAnswerInTimeCancelsTheTimeout() = runTest {
        val viewer = controller()
        answered(viewer)

        advanceTimeBy(60_000)
        runCurrent()

        assertEquals(listOf("answer cmd-1 view-1 answer-view-1"), outbox.sent)
    }

    @Test
    fun anOfferThePeerRejectsFailsWithOfferRejected() = runTest {
        val viewer = controller()
        viewer.receive(request())
        runCurrent()

        engine.events[0].rejected("could not set the offer: bad sdp")
        runCurrent()

        assertEquals(listOf("failed cmd-1 view-1 OFFER_REJECTED could not set the offer: bad sdp"), outbox.sent)
        assertEquals(ViewerStatus.IDLE, viewer.status.value)
        assertTrue(engine.peers[0].closed)
    }

    @Test
    fun aMalformedOfferIsAnsweredWithoutStartingAView() = runTest {
        val viewer = controller()

        viewer.receive(ViewerFrame.Rejected(RejectedView("cmd-9", "view-9", "offer must be an SDP offer")))
        runCurrent()

        assertEquals(listOf("failed cmd-9 view-9 OFFER_REJECTED offer must be an SDP offer"), outbox.sent)
        assertTrue(engine.offers.isEmpty())
        assertEquals(ViewerStatus.IDLE, viewer.status.value)
    }

    @Test
    fun anOfferIsRefusedWhenTheTvMayNotOpenTheScreen() = runTest {
        effects.allowed = false
        val viewer = controller()

        viewer.receive(request())
        runCurrent()

        assertTrue(outbox.sent[0].startsWith("failed cmd-1 view-1 OFFER_REJECTED"))
        assertTrue(engine.offers.isEmpty())
    }

    @Test
    fun noMediaForFifteenSecondsAfterConnectingLosesTheConnection() = runTest {
        val viewer = controller()
        answered(viewer)
        engine.events[0].connected()
        runCurrent()

        advanceTimeBy(14_999)
        runCurrent()
        assertEquals(ViewerState.CONNECTING, viewer.status.value.state)

        advanceTimeBy(1)
        runCurrent()

        assertEquals("ended view-1 CONNECTION_LOST", outbox.sent.last())
    }

    @Test
    fun mediaKeepsTheConnectionAliveAndSilenceAfterItLosesIt() = runTest {
        val viewer = controller()
        answered(viewer)
        engine.events[0].connected()
        runCurrent()
        repeat(4) {
            advanceTimeBy(10_000)
            engine.events[0].mediaFlowing()
            runCurrent()
        }
        assertEquals(ViewerState.PLAYING, viewer.status.value.state)

        advanceTimeBy(15_000)
        runCurrent()

        assertEquals("ended view-1 CONNECTION_LOST", outbox.sent.last())
    }

    @Test
    fun noMediaIsNotWatchedBeforeTheConnectionIsUp() = runTest {
        val viewer = controller()
        answered(viewer)

        advanceTimeBy(120_000)
        runCurrent()

        assertEquals(listOf("answer cmd-1 view-1 answer-view-1"), outbox.sent)
    }

    @Test
    fun aFailedPeerConnectionLosesTheConnection() = runTest {
        val viewer = controller()
        answered(viewer)

        engine.events[0].failed()
        runCurrent()

        assertEquals("ended view-1 CONNECTION_LOST", outbox.sent.last())
        assertEquals(ViewerStatus.IDLE, viewer.status.value)
    }

    @Test
    fun anAnswerThatCouldNotBeDeliveredDropsTheViewWithoutAHoldOrAnEnd() = runTest {
        outbox.delivers = false
        val viewer = controller()

        answered(viewer)

        assertEquals(listOf("answer cmd-1 view-1 answer-view-1"), outbox.sent)
        assertTrue(holds.holds.isEmpty())
        assertEquals(ViewerStatus.IDLE, viewer.status.value)
        assertTrue(engine.peers[0].closed)
    }

    @Test
    fun eventsFromAClosedViewAreIgnored() = runTest {
        val viewer = controller()
        answered(viewer)
        viewer.userLeft()
        runCurrent()
        val sent = outbox.sent.size

        engine.events[0].failed()
        engine.events[0].mediaFlowing()
        engine.events[0].answered("late")
        runCurrent()

        assertEquals(sent, outbox.sent.size)
        assertEquals(ViewerStatus.IDLE, viewer.status.value)
    }
}
