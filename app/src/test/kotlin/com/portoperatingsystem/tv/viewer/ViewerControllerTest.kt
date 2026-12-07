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

private class FakePeer : OfferedPeer {
    var closed = false
    val answers = mutableListOf<String>()
    val sent = mutableListOf<String>()
    val openChannels = mutableSetOf<String>()

    override fun close() {
        closed = true
    }

    override fun applyAnswer(sdp: String) {
        answers += sdp
    }

    override fun send(channel: String, data: String): Boolean {
        if (channel !in openChannels) return false
        sent += "$channel:$data"
        return true
    }
}

private class FakeEngine : ViewerEngine {
    val peers = mutableListOf<FakePeer>()
    val events = mutableListOf<PeerEvents>()
    val offers = mutableListOf<String>()
    val offerRequests = mutableListOf<OfferRequest>()

    override fun open(offerSdp: String, events: PeerEvents): ViewerPeer {
        offers += offerSdp
        this.events += events
        return FakePeer().also { peers += it }
    }

    override fun offer(request: OfferRequest, events: PeerEvents): OfferedPeer {
        offerRequests += request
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

    override fun offer(commandId: String, viewId: String, sdp: String, done: (delivered: Boolean) -> Unit) {
        sent += "offer $commandId $viewId $sdp"
        done(delivers)
    }

    override fun accepted(commandId: String, viewId: String) {
        sent += "accepted $commandId $viewId"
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

    private fun offerFrame(viewId: String = "view-1", commandId: String = "cmd-1", maxDurationSeconds: Int = 3600) =
        ViewerFrame.Offer(
            OfferRequest(commandId, viewId, listOf(DataChannelSpec("session", 0)), "Avatar", maxDurationSeconds)
        )

    private fun answerFrame(viewId: String = "view-1", commandId: String = "cmd-2") =
        ViewerFrame.Answer(commandId, viewId, "answer-$viewId")

    private fun TestScope.offered(viewer: ViewerController, frame: ViewerFrame.Offer = offerFrame()): PeerEvents {
        val index = engine.events.size
        viewer.receive(frame)
        runCurrent()
        engine.events[index].offered("offer-${frame.request.viewId}")
        runCurrent()
        return engine.events[index]
    }

    private fun TestScope.accepted(viewer: ViewerController, frame: ViewerFrame.Offer = offerFrame()): PeerEvents {
        val events = offered(viewer, frame)
        viewer.receive(answerFrame(frame.request.viewId))
        runCurrent()
        events.answerApplied()
        runCurrent()
        return events
    }

    @Test
    fun anOfferRequestOpensAnOfferedViewThatIsConnectingAndNotYetShown() = runTest {
        val viewer = controller()

        viewer.receive(offerFrame())
        runCurrent()

        assertEquals(listOf(offerFrame().request), engine.offerRequests)
        assertEquals(ViewerStatus(ViewerState.CONNECTING, "view-1", "Avatar"), viewer.status.value)
        assertTrue(outbox.sent.isEmpty())
        assertEquals(0, effects.shown)
    }

    @Test
    fun theOfferIsPostedWithTheCommandIdAndNoHoldOpens() = runTest {
        val viewer = controller()

        offered(viewer)

        assertEquals(listOf("offer cmd-1 view-1 offer-view-1"), outbox.sent)
        assertTrue(holds.holds.isEmpty())
        assertEquals(0, effects.shown)
    }

    @Test
    fun anOfferThatGathersTooSlowlyFailsWithOfferTimeoutAfterFiveSeconds() = runTest {
        val viewer = controller()
        viewer.receive(offerFrame())
        runCurrent()

        advanceTimeBy(4_999)
        runCurrent()
        assertTrue(outbox.sent.isEmpty())
        advanceTimeBy(1)
        runCurrent()

        assertEquals(1, outbox.sent.size)
        assertTrue(outbox.sent[0].startsWith("failed cmd-1 view-1 OFFER_TIMEOUT"))
        assertEquals(ViewerStatus.IDLE, viewer.status.value)
        assertTrue(engine.peers[0].closed)
    }

    @Test
    fun anOfferThePeerCannotMakeFailsWithOfferRejected() = runTest {
        val viewer = controller()
        viewer.receive(offerFrame())
        runCurrent()

        engine.events[0].rejected("could not create the offer: boom")
        runCurrent()

        assertEquals(listOf("failed cmd-1 view-1 OFFER_REJECTED could not create the offer: boom"), outbox.sent)
        assertEquals(ViewerStatus.IDLE, viewer.status.value)
    }

    @Test
    fun anOfferRequestIsRefusedWhenTheTvMayNotOpenTheScreen() = runTest {
        effects.allowed = false
        val viewer = controller()

        viewer.receive(offerFrame())
        runCurrent()

        assertTrue(outbox.sent[0].startsWith("failed cmd-1 view-1 OFFER_REJECTED"))
        assertTrue(engine.offerRequests.isEmpty())
    }

    @Test
    fun theAnswerIsAppliedThenAcceptedShownAndTheViewPlaysWhenMediaFlows() = runTest {
        val viewer = controller()
        val events = offered(viewer)

        viewer.receive(answerFrame())
        runCurrent()

        assertEquals(listOf("answer-view-1"), (engine.peers[0] as FakePeer).answers)
        assertEquals(0, effects.shown)
        assertEquals(listOf("offer cmd-1 view-1 offer-view-1"), outbox.sent)

        events.answerApplied()
        runCurrent()

        assertEquals("accepted cmd-2 view-1", outbox.sent.last())
        assertEquals(1, effects.shown)
        assertEquals(ViewerState.CONNECTING, viewer.status.value.state)
        events.connected()
        events.mediaFlowing()
        runCurrent()
        assertEquals(ViewerStatus(ViewerState.PLAYING, "view-1", "Avatar"), viewer.status.value)
    }

    @Test
    fun theAnswerCancelsTheNoAnswerTimer() = runTest {
        val viewer = controller()
        accepted(viewer)

        advanceTimeBy(60_000)
        runCurrent()

        assertEquals(listOf("offer cmd-1 view-1 offer-view-1", "accepted cmd-2 view-1"), outbox.sent)
    }

    @Test
    fun anAnswerForAnotherViewIsRejectedAndTheOfferedViewStays() = runTest {
        val viewer = controller()
        offered(viewer)

        viewer.receive(answerFrame(viewId = "other"))
        runCurrent()

        assertTrue(outbox.sent.last().startsWith("failed cmd-2 other ANSWER_REJECTED"))
        assertEquals("view-1", viewer.status.value.viewId)
        assertTrue((engine.peers[0] as FakePeer).answers.isEmpty())
    }

    @Test
    fun anAnswerWithNoViewOrForAnAnsweredViewOrBeforeTheOfferIsRejected() = runTest {
        val viewer = controller()
        viewer.receive(answerFrame())
        runCurrent()
        assertTrue(outbox.sent.last().startsWith("failed cmd-2 view-1 ANSWER_REJECTED"))

        // Still gathering: nothing to answer yet.
        viewer.receive(offerFrame())
        runCurrent()
        viewer.receive(answerFrame())
        runCurrent()
        assertTrue(outbox.sent.last().startsWith("failed cmd-2 view-1 ANSWER_REJECTED"))
        assertTrue((engine.peers[0] as FakePeer).answers.isEmpty())

        // A view the caller offered (not the TV) takes no answer.
        val other = controller()
        answered(other, request(viewId = "view-3", commandId = "cmd-3"), index = 1)
        other.receive(answerFrame(viewId = "view-3", commandId = "cmd-4"))
        runCurrent()
        assertTrue(outbox.sent.last().startsWith("failed cmd-4 view-3 ANSWER_REJECTED"))
    }

    @Test
    fun aSecondAnswerIsRejected() = runTest {
        val viewer = controller()
        accepted(viewer)

        viewer.receive(answerFrame(commandId = "cmd-3"))
        runCurrent()

        assertTrue(outbox.sent.last().startsWith("failed cmd-3 view-1 ANSWER_REJECTED"))
        assertEquals(1, (engine.peers[0] as FakePeer).answers.size)
        assertEquals("view-1", viewer.status.value.viewId)
    }

    @Test
    fun anAnswerThatDoesNotApplyIsRejectedAndTheViewDropped() = runTest {
        val viewer = controller()
        val events = offered(viewer)
        viewer.receive(answerFrame())
        runCurrent()

        events.rejected("could not set the answer: bad sdp")
        runCurrent()

        assertEquals("failed cmd-2 view-1 ANSWER_REJECTED could not set the answer: bad sdp", outbox.sent.last())
        assertEquals(ViewerStatus.IDLE, viewer.status.value)
        assertTrue(engine.peers[0].closed)
        assertEquals(0, effects.shown)
    }

    @Test
    fun noAnswerIn35SecondsEndsTheViewWithNoAnswer() = runTest {
        val viewer = controller()
        offered(viewer)

        advanceTimeBy(34_999)
        runCurrent()
        assertEquals(ViewerState.CONNECTING, viewer.status.value.state)
        advanceTimeBy(1)
        runCurrent()

        assertEquals("ended view-1 NO_ANSWER", outbox.sent.last())
        assertEquals(ViewerStatus.IDLE, viewer.status.value)
        assertTrue(engine.peers[0].closed)
    }

    @Test
    fun stopViewingEndsAnOfferedViewInEveryPhase() = runTest {
        val viewer = controller()

        // Offering.
        viewer.receive(offerFrame())
        runCurrent()
        viewer.receive(ViewerFrame.Stop("view-1"))
        runCurrent()
        assertEquals(ViewerStatus.IDLE, viewer.status.value)
        assertTrue(engine.peers[0].closed)

        // Waiting for the answer.
        offered(viewer, offerFrame(commandId = "cmd-5"))
        viewer.receive(ViewerFrame.Stop("view-1"))
        runCurrent()
        assertEquals("ended view-1 STOPPED_BY_REQUEST", outbox.sent.last())
        assertEquals(ViewerStatus.IDLE, viewer.status.value)

        // Playing.
        val events = accepted(viewer, offerFrame(commandId = "cmd-6"))
        events.connected()
        events.mediaFlowing()
        runCurrent()
        viewer.receive(ViewerFrame.Stop("view-1"))
        runCurrent()
        assertEquals("ended view-1 STOPPED_BY_REQUEST", outbox.sent.last())
        assertEquals(ViewerStatus.IDLE, viewer.status.value)
    }

    @Test
    fun aNewViewReplacesAnOfferedViewAndAnOfferReplacesAnAnsweredOne() = runTest {
        val viewer = controller()
        accepted(viewer)

        answered(viewer, request(viewId = "view-2", commandId = "cmd-7"))
        assertEquals("ended view-1 REPLACED", outbox.sent[outbox.sent.size - 2])
        assertTrue(engine.peers[0].closed)

        offered(viewer, offerFrame(viewId = "view-3", commandId = "cmd-8"))
        assertEquals("ended view-2 REPLACED", outbox.sent[outbox.sent.size - 2])
        assertEquals("view-3", viewer.status.value.viewId)
    }

    @Test
    fun anAcceptedViewHasTheUsualMaxDurationAndConnectionRules() = runTest {
        val viewer = controller()
        val events = accepted(viewer, offerFrame(maxDurationSeconds = 10))
        events.connected()
        runCurrent()

        advanceTimeBy(10_000)
        runCurrent()
        assertEquals("ended view-1 MAX_DURATION", outbox.sent.last())

        val second = accepted(viewer, offerFrame(commandId = "cmd-9"))
        second.connected()
        runCurrent()
        advanceTimeBy(15_000)
        runCurrent()
        assertEquals("ended view-1 CONNECTION_LOST", outbox.sent.last())
    }

    @Test
    fun leavingTheScreenEndsAnAcceptedViewAsStoppedByTheUser() = runTest {
        val viewer = controller()
        accepted(viewer)

        viewer.userLeft()
        runCurrent()

        assertEquals("ended view-1 STOPPED_BY_USER", outbox.sent.last())
    }

    @Test
    fun anOfferThatCouldNotBeDeliveredDropsTheView() = runTest {
        outbox.delivers = false
        val viewer = controller()

        offered(viewer)

        assertEquals(listOf("offer cmd-1 view-1 offer-view-1"), outbox.sent)
        assertEquals(ViewerStatus.IDLE, viewer.status.value)
        assertTrue(engine.peers[0].closed)
    }

    @Test
    fun dataIsSentOnTheNamedChannelOnlyWhenItIsOpen() = runTest {
        val viewer = controller()
        accepted(viewer)
        val peer = engine.peers[0] as FakePeer

        viewer.receive(ViewerFrame.Send("view-1", "session", "closed"))
        runCurrent()
        assertTrue(peer.sent.isEmpty())

        peer.openChannels += "session"
        viewer.receive(ViewerFrame.Send("view-1", "session", "{\"interrupt\":true}"))
        viewer.receive(ViewerFrame.Send("view-1", "other", "unknown channel"))
        viewer.receive(ViewerFrame.Send("view-2", "session", "other view"))
        runCurrent()

        assertEquals(listOf("session:{\"interrupt\":true}"), peer.sent)
        assertEquals(ViewerState.CONNECTING, viewer.status.value.state)
    }

    @Test
    fun dataForNoViewOrAnAnsweredViewIsDroppedWithoutAReply() = runTest {
        val viewer = controller()
        viewer.receive(ViewerFrame.Send("view-1", "session", "x"))
        runCurrent()

        answered(viewer)
        (engine.peers[0] as FakePeer).openChannels += "session"
        viewer.receive(ViewerFrame.Send("view-1", "session", "x"))
        runCurrent()

        // The fake's peers are all offered peers, so only the view decides: a caller-offered view takes no data.
        assertTrue((engine.peers[0] as FakePeer).sent.isEmpty())
        assertFalse(outbox.sent.any { it.startsWith("failed") })
    }
}
