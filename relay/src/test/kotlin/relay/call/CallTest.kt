@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package relay.call

import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.put
import relay.account.SessionExpired

/** A call on fake bridges. [refusals] are used by the first openings, in order. */
private class Rig(private val test: TestScope, vararg refusals: Exception) {
    val bridges = mutableListOf<FakeBridge>()
    val openedAt = mutableListOf<Long>()
    val events = mutableListOf<CallEvent>()
    var context = emptyList<Line>()
    var gate: CompletableDeferred<Unit>? = null
    var script: (FakeRealtime) -> Unit = {}
    private val refusals = refusals.toMutableList()

    private val clock = object : Clock() {
        override fun instant(): Instant = Instant.ofEpochMilli(test.testScheduler.currentTime)
        override fun getZone(): ZoneId = ZoneOffset.UTC
        override fun withZone(zone: ZoneId): Clock = this
    }

    val call = Call(
        test.backgroundScope,
        clock,
        {
            FakeBridge(this.refusals.removeFirstOrNull()).also { bridge ->
                bridges += bridge
                openedAt += test.testScheduler.currentTime
                gate?.let { bridge.openGate = { it.await() } }
                script(bridge.server)
            }
        },
        { Auth("https://example.invalid", "token", "model") },
        { context },
    )

    init {
        test.backgroundScope.launch { call.events.collect { events += it } }
    }

    val server get() = bridges.last().server
    val sent get() = server.received.filter { it.kind() != "input_audio_buffer.append" }
    val appends get() = server.received.filter { it.kind() == "input_audio_buffer.append" }.map { it.pcm() }
    fun voiceBytes() = appends.filter { block -> block.any { it != 0.toByte() } }.sumOf { it.size }
    fun silences() = appends.filter { block -> block.size == 9600 && block.all { it == 0.toByte() } }.size

    /** [millis] of microphone, non-zero. */
    fun talk(millis: Int = 200) = call.audio(ByteArray(millis * 32) { 1 })

    fun start(millis: Int = 200) {
        call.startTake()
        talk(millis)
        test.runCurrent()
    }

    fun end() = test.backgroundScope.async { call.endTake() }.also { test.runCurrent() }

    fun pass(millis: Long) {
        test.advanceTimeBy(millis)
        test.runCurrent()
    }

    /** A take of one segment, transcribed at once. */
    suspend fun understood(itemId: String, text: String): Take.Understood {
        start()
        server.hear(itemId, text)
        test.runCurrent()
        return assertIs(end().await())
    }

    fun clean() = assertEquals(emptyList(), bridges.flatMap { it.server.refused })
}

class CallTest {
    @Test
    fun voiceSpokenBeforeTheCallIsReadyIsKeptAndSentInBlocksOf40Ms() = runTest {
        val rig = Rig(this)
        val gate = CompletableDeferred<Unit>().also { rig.gate = it }
        rig.start(1000)
        assertTrue(rig.appends.isEmpty())
        gate.complete(Unit)
        runCurrent()
        assertEquals(24, rig.appends.size) // the last one waits to be full
        assertTrue(rig.appends.all { it.size == 1920 })
        rig.clean()
    }

    @Test
    fun voiceKeptBeforeReadyIsBoundedAndAPartialTakeIsNotUsed() = runTest {
        val rig = Rig(this)
        val gate = CompletableDeferred<Unit>().also { rig.gate = it }
        rig.start(31_000)
        gate.complete(Unit)
        runCurrent()
        assertEquals(30 * 48_000, rig.voiceBytes())
        rig.server.hear("a", "the beginning")
        assertEquals(Take.Unavailable, rig.end().await())
    }

    @Test
    fun segmentsAreJoinedInTheOrderOfTheMicrophoneAndOneResponseIsAsked() = runTest {
        val rig = Rig(this)
        rig.start()
        rig.server.started("a")
        rig.server.stopped("a")
        // A pause in the question, then the second half is transcribed first.
        rig.server.started("b")
        rig.server.stopped("b")
        rig.server.transcribed("b", "the second half")
        val result = rig.end()
        rig.pass(1000)
        assertTrue(result.isActive)
        rig.server.transcribed("a", "the first half")
        val take = assertIs<Take.Understood>(result.await())
        assertEquals("the first half the second half", take.text)
        assertEquals("b", take.lastItemId)
        assertEquals(listOf("a", "b"), take.itemIds)
        assertTrue(rig.sent.isEmpty(), "nothing is asked before the caller asks")
        rig.call.respond(take)
        runCurrent()
        assertEquals(listOf(event("bridge.respond") { put("item_id", "b") }), rig.sent)
        rig.clean()
    }

    @Test
    fun silenceFollowsSendAtTheRealPaceAndTheTakeEndsAfter800Ms() = runTest {
        val rig = Rig(this)
        rig.start()
        rig.server.hear("a", "hello")
        val result = rig.end()
        assertEquals(1, rig.silences())
        rig.pass(200)
        assertEquals(2, rig.silences())
        rig.pass(500)
        assertEquals(4, rig.silences())
        assertTrue(result.isActive)
        rig.pass(100)
        assertTrue(result.isCompleted)
        rig.pass(2000)
        assertEquals(4, rig.silences())
        rig.clean()
    }

    @Test
    fun silenceGoesOnWhileASegmentIsOpenThreeSecondsAtMost() = runTest {
        val rig = Rig(this)
        rig.start()
        rig.server.started("a")
        val result = rig.end()
        rig.pass(5000)
        assertEquals(15, rig.silences())
        rig.server.transcribed("a", "at last")
        assertIs<Take.Understood>(result.await())
    }

    @Test
    fun aSegmentDetectedAfterSendIsPartOfTheTake() = runTest {
        val rig = Rig(this)
        rig.start()
        val result = rig.end()
        rig.pass(600)
        rig.server.started("a")
        rig.pass(600)
        rig.server.stopped("a")
        rig.server.transcribed("a", "late words")
        rig.pass(50)
        assertTrue(result.isActive, "700 ms without a new segment")
        rig.pass(100)
        assertEquals("late words", assertIs<Take.Understood>(result.await()).text)
    }

    @Test
    fun aShortSentenceDuringASlowOpeningIsNotLostAndDelaysStartWhenItIsSent() = runTest {
        val rig = Rig(this)
        val gate = CompletableDeferred<Unit>().also { rig.gate = it }
        rig.start(300)
        val result = rig.end()
        rig.pass(20_000)
        assertTrue(result.isActive)
        gate.complete(Unit)
        runCurrent()
        assertEquals(300 * 48, rig.voiceBytes() + 2) // the resampler holds the last sample
        rig.pass(1000)
        assertTrue(result.isActive)
        rig.server.hear("a", "yes")
        assertEquals("yes", assertIs<Take.Understood>(result.await()).text)
        rig.clean()
    }

    @Test
    fun nothingHeardIsNotUnderstoodAfterOneSecondAndAHalf() = runTest {
        val rig = Rig(this)
        rig.start()
        val result = rig.end()
        rig.pass(1400)
        assertTrue(result.isActive)
        rig.pass(100)
        assertEquals(Take.NotUnderstood, result.await())
    }

    @Test
    fun emptyAndFailedSegments() = runTest {
        val rig = Rig(this)
        rig.start()
        rig.server.hear("a", "")
        assertEquals(Take.NotUnderstood, rig.end().await())
        rig.start()
        rig.server.hear("b", null)
        assertEquals(Take.NotUnderstood, rig.end().await())
        rig.start()
        rig.server.hear("c", "half")
        rig.server.hear("d", null)
        assertEquals(Take.Unavailable, rig.end().await())
    }

    @Test
    fun aTranscriptionThatTakesMoreThan15SecondsClosesTheCall() = runTest {
        val rig = Rig(this)
        rig.start()
        rig.server.hear("a", "half")
        rig.server.started("b")
        val result = rig.end()
        rig.pass(14_900)
        assertTrue(result.isActive)
        rig.pass(100)
        assertEquals(Take.Unavailable, result.await())
        assertTrue(rig.bridges.single().closed)
        assertIs<BridgeFailed>(rig.events.filterIsInstance<CallEvent.Closed>().single().cause)
    }

    @Test
    fun aSegmentBelongsToTheTakeOpenWhenItStarts() = runTest {
        val rig = Rig(this)
        rig.start()
        rig.server.started("a")
        val first = rig.end()
        rig.start()
        rig.server.started("b")
        rig.server.transcribed("b", "second take")
        rig.server.transcribed("a", "first take")
        val second = rig.end()
        rig.pass(1000)
        assertEquals("first take", assertIs<Take.Understood>(first.await()).text)
        assertEquals("second take", assertIs<Take.Understood>(second.await()).text)
    }

    @Test
    fun discardDuringTranscriptionClosesTheCallAndTheNextOneIsNew() = runTest {
        val rig = Rig(this)
        rig.start()
        rig.server.started("a")
        val result = rig.end()
        rig.call.discard()
        assertEquals(Take.Unavailable, result.await())
        assertTrue(rig.bridges.single().closed)
        assertNull(rig.events.filterIsInstance<CallEvent.Closed>().single().cause)
        rig.start()
        assertEquals(2, rig.bridges.size)
    }

    @Test
    fun discardDuringTheOpeningSendsNothing() = runTest {
        val rig = Rig(this)
        rig.gate = CompletableDeferred()
        rig.start()
        rig.call.discard()
        rig.gate!!.complete(Unit)
        runCurrent()
        assertTrue(rig.bridges.single().closed)
        assertTrue(rig.server.received.isEmpty())
    }

    @Test
    fun responsesAreAskedOneAtATimeAndTheNextWaitsForTheEndOfTheSound() = runTest {
        val rig = Rig(this)
        val first = rig.understood("a", "one")
        val second = rig.understood("b", "two")
        rig.call.respond(first)
        runCurrent()
        rig.call.respond(second)
        runCurrent()
        assertEquals(1, rig.sent.size)
        rig.server.created("r1", "input_item_id" to "a")
        rig.server.speak("r1", "answer")
        rig.server.done("r1")
        runCurrent()
        assertEquals(1, rig.sent.size, "the sound is still playing")
        rig.call.playbackIdle("r1")
        runCurrent()
        assertEquals(2, rig.sent.size)
        val started = rig.events.filterIsInstance<CallEvent.ResponseStarted>().single()
        assertEquals(CallEvent.ResponseStarted("r1", "a", null, true), started)
        rig.clean()
    }

    @Test
    fun aResponseNobodyAskedForIsReportedAndBlocksTheQueueUntilItEnds() = runTest {
        val rig = Rig(this)
        val take = rig.understood("a", "one")
        rig.server.created("auto")
        runCurrent()
        rig.call.respond(take)
        runCurrent()
        assertTrue(rig.sent.isEmpty())
        rig.server.done("auto")
        runCurrent()
        assertEquals(1, rig.sent.size)
        assertEquals(false, rig.events.filterIsInstance<CallEvent.ResponseStarted>().single().requested)
        rig.clean()
    }

    @Test
    fun aDelegatedRequestIsReportedAndItsResultIsSpokenAfterTheResponse() = runTest {
        val rig = Rig(this)
        rig.call.respond(rig.understood("a", "question").also { runCurrent() })
        runCurrent()
        rig.server.created("r1", "input_item_id" to "a")
        rig.server.delegate("r1", "call-1", "look it up")
        runCurrent()
        val asked = rig.events.filterIsInstance<CallEvent.FunctionRequested>().single()
        assertEquals(CallEvent.FunctionRequested("r1", "call-1", "a", "look it up"), asked)
        rig.call.result("call-1", "completed", "found")
        rig.call.result("call-1", "completed", "found twice")
        runCurrent()
        assertEquals(listOf("bridge.respond", "bridge.result"), rig.sent.map { it.kind() })
        rig.server.done("r1")
        runCurrent()
        assertEquals("call-1", rig.sent.last().value("call_id"))
        rig.clean()
    }

    @Test
    fun theConversationIsSentWhenReadyThenOnlyWhenItChanged() = runTest {
        val rig = Rig(this)
        rig.context = listOf(Line("user", "x".repeat(40_000)), Line("assistant", "earlier"))
        val first = rig.understood("a", "one")
        assertEquals(listOf("bridge.context"), rig.sent.map { it.kind() })
        rig.call.respond(first)
        runCurrent()
        rig.server.created("r1")
        rig.server.done("r1")
        val second = rig.understood("b", "two")
        rig.context += Line("user", "later")
        rig.call.respond(second)
        runCurrent()
        assertEquals(listOf("bridge.context", "bridge.respond", "bridge.context", "bridge.respond"), rig.sent.map { it.kind() })
        assertEquals(3, (rig.sent[2].getValue("messages") as JsonArray).size)
        rig.clean()
    }

    @Test
    fun aPingLeavesEvery10SecondsAndASilentServerEndsTheCallAfter45() = runTest {
        val rig = Rig(this)
        rig.start()
        rig.pass(60_000)
        assertEquals(6, rig.sent.count { it.kind() == "bridge.ping" })
        assertTrue(rig.events.none { it is CallEvent.Closed })
        rig.server.answersPings = false
        rig.pass(45_200)
        assertTrue(rig.events.any { it is CallEvent.Closed })
    }

    @Test
    fun onlyAFatalErrorClosesTheCall() = runTest {
        val rig = Rig(this)
        rig.start()
        rig.server.emit(event("bridge.error") { put("fatal", false) })
        runCurrent()
        assertTrue(!rig.bridges.single().closed)
        rig.server.emit(event("bridge.error"))
        runCurrent()
        assertTrue(rig.bridges.single().closed)
    }

    @Test
    fun aLostConnectionEndsTheTake() = runTest {
        val rig = Rig(this)
        rig.start()
        rig.bridges.single().lose(BridgeFailed(1006))
        runCurrent()
        assertEquals(Take.Unavailable, rig.end().await())
        assertEquals(1006, (rig.events.filterIsInstance<CallEvent.Closed>().single().cause as BridgeFailed).code)
    }

    @Test
    fun aRefusedCallIsTriedThreeTimesInSixSeconds() = runTest {
        val rig = Rig(this, BridgeFailed(), BridgeFailed(), BridgeFailed())
        rig.start()
        val result = rig.end()
        delay(10_000)
        assertEquals(listOf(0L, 2000L, 6000L), rig.openedAt)
        assertEquals(Take.Unavailable, result.await())
        assertTrue(rig.bridges.all { it.closed })
    }

    @Test
    fun anExpiredSessionIsNotTriedAgain() = runTest {
        val rig = Rig(this, SessionExpired())
        rig.start()
        delay(10_000)
        assertEquals(1, rig.bridges.size)
        assertIs<SessionExpired>(rig.events.filterIsInstance<CallEvent.Closed>().single().cause)
    }
}
