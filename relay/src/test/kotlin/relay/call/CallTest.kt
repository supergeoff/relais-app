@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package relay.call

import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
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
    fun twoSecondsOfSilenceFollowSendAtOnceAndTheTakeEndsAfter800Ms() = runTest {
        val rig = Rig(this)
        rig.start()
        rig.server.hear("a", "hello")
        val result = rig.end()
        assertEquals(10, rig.silences())
        rig.pass(700)
        assertTrue(result.isActive)
        rig.pass(100)
        assertTrue(result.isCompleted)
        rig.pass(2000)
        assertEquals(10, rig.silences())
        rig.clean()
    }

    @Test
    fun whileASegmentStaysOpenSilenceGoesOnAtTheRealPaceThreeSecondsAtMost() = runTest {
        val rig = Rig(this)
        rig.start()
        rig.server.started("a")
        val result = rig.end()
        assertEquals(10, rig.silences())
        rig.pass(200)
        assertEquals(11, rig.silences())
        rig.pass(200)
        assertEquals(12, rig.silences())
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

    private fun FakeRealtime.bytesOf(value: Int) = received
        .filter { it.kind() == "input_audio_buffer.append" }
        .sumOf { command -> command.pcm().count { it == value.toByte() } }

    private fun Rig.say(value: Int) {
        call.audio(ByteArray(200 * 32) { value.toByte() })
    }

    @Test
    fun onASlowOpeningTheSecondTakeWaitsForTheResultOfTheFirst() = runTest {
        val rig = Rig(this)
        val gate = CompletableDeferred<Unit>().also { rig.gate = it }
        rig.call.startTake()
        rig.say(1)
        val first = rig.end()
        rig.call.startTake()
        rig.say(2)
        val second = rig.end()
        gate.complete(Unit)
        runCurrent()
        assertTrue(rig.server.bytesOf(1) > 0)
        assertEquals(0, rig.server.bytesOf(2))
        rig.server.hear("a", "first")
        rig.pass(400)
        assertEquals(10, rig.silences())
        assertEquals(0, rig.server.bytesOf(2))
        rig.pass(400)
        assertEquals("first", assertIs<Take.Understood>(first.await()).text)
        assertTrue(rig.server.bytesOf(2) > 0)
        rig.server.hear("b", "second")
        assertEquals("second", assertIs<Take.Understood>(second.await()).text)
        rig.clean()
    }

    @Test
    fun aTakeStartedDuringAnOpenSegmentIsHeldAndTheSegmentKeepsItsTake() = runTest {
        val rig = Rig(this)
        rig.call.startTake()
        rig.say(1)
        runCurrent()
        rig.server.started("a")
        val first = rig.end()
        rig.call.startTake()
        rig.say(2)
        rig.pass(600)
        assertEquals(0, rig.server.bytesOf(2))
        assertEquals(13, rig.silences(), "the first take still needs its silence")
        rig.server.stopped("a")
        rig.server.transcribed("a", "first")
        rig.pass(800)
        assertEquals("first", assertIs<Take.Understood>(first.await()).text)
        assertTrue(rig.server.bytesOf(2) > 0)
        rig.server.hear("b", "second")
        assertEquals("second", assertIs<Take.Understood>(rig.end().await()).text)
    }

    @Test
    fun theSecondTakeHeldBehindTheFirstGetsNoSilenceOfItsOwn() = runTest {
        val rig = Rig(this)
        rig.start()
        rig.server.started("a")
        rig.end()
        rig.call.startTake()
        rig.say(2)
        rig.end()
        rig.pass(5000)
        assertEquals(15, rig.silences())
    }

    @Test
    fun noResponseIsAskedWhileATakeIsOpenOrAwaitsItsResult() = runTest {
        val rig = Rig(this)
        val take = rig.understood("a", "one")
        rig.start()
        rig.call.respond(take)
        runCurrent()
        assertTrue(rig.sent.isEmpty(), "a take is open")
        val result = rig.end()
        rig.pass(500)
        assertTrue(rig.sent.isEmpty(), "a take awaits its result")
        rig.pass(1000)
        assertEquals(Take.NotUnderstood, result.await())
        assertEquals(listOf("bridge.respond"), rig.sent.map { it.kind() })
    }

    @Test
    fun aFunctionResultIsSpokenOnlyOnceTheTakeIsOver() = runTest {
        val rig = Rig(this)
        rig.call.respond(rig.understood("a", "question"))
        runCurrent()
        rig.server.created("r1", "input_item_id" to "a")
        rig.server.delegate("r1", "call-1", "look it up")
        rig.server.done("r1")
        rig.start()
        rig.call.result("call-1", "completed", "found")
        runCurrent()
        assertEquals(listOf("bridge.respond", "bridge.result"), rig.sent.map { it.kind() })
        rig.call.discard()
        rig.clean()
    }

    @Test
    fun aResponseWaitsForASegmentStillBeingTranscribed() = runTest {
        val rig = Rig(this)
        val take = rig.understood("a", "one")
        rig.server.started("noise")
        runCurrent()
        rig.call.respond(take)
        runCurrent()
        assertTrue(rig.sent.isEmpty())
        rig.server.stopped("noise")
        rig.server.transcribed("noise", "")
        runCurrent()
        assertEquals(listOf("bridge.respond"), rig.sent.map { it.kind() })
        rig.clean()
    }

    @Test
    fun aSegmentStartedAfterTheTakeGetsSilenceAndEndsTheCallIfItStaysOpen() = runTest {
        val rig = Rig(this)
        rig.understood("a", "one")
        val before = rig.silences()
        rig.server.started("late")
        rig.pass(150)
        assertEquals(before + 10, rig.silences())
        rig.pass(2750)
        assertEquals(before + 15, rig.silences())
        assertTrue(rig.events.none { it is CallEvent.Closed })
        rig.pass(200)
        assertIs<BridgeFailed>(rig.events.filterIsInstance<CallEvent.Closed>().single().cause)
        assertEquals(before + 15, rig.silences())
    }

    @Test
    fun theVoiceOfANewTakeWaitsForTheEndOfALateSegment() = runTest {
        val rig = Rig(this)
        rig.understood("a", "one")
        rig.server.started("late")
        runCurrent()
        rig.call.startTake()
        rig.say(2)
        rig.pass(500)
        assertEquals(0, rig.server.bytesOf(2))
        rig.server.stopped("late")
        runCurrent()
        assertTrue(rig.server.bytesOf(2) > 0)
        rig.server.transcribed("late", "noise")
        rig.server.hear("b", "two")
        assertEquals("two", assertIs<Take.Understood>(rig.end().await()).text)
        rig.clean()
    }

    @Test
    fun aLateSegmentThatStaysOpenEndsTheCallEvenWithATakeWaiting() = runTest {
        val rig = Rig(this)
        rig.understood("a", "one")
        rig.server.started("late")
        runCurrent()
        rig.call.startTake()
        rig.say(2)
        val result = rig.end()
        rig.pass(3200)
        assertEquals(Take.Unavailable, result.await())
        assertEquals(0, rig.server.bytesOf(2))
    }

    @Test
    fun twoRequestsForOneTakeSendOne() = runTest {
        val rig = Rig(this)
        val take = rig.understood("a", "one")
        assertTrue(rig.call.respond(take))
        assertTrue(rig.call.respond(take))
        runCurrent()
        rig.server.created("r1", "input_item_id" to "a")
        rig.server.done("r1")
        runCurrent()
        assertEquals(1, rig.sent.size)
        rig.clean()
    }

    @Test
    fun respondSaysNoForAnUnknownTakeOrAClosedCall() = runTest {
        val rig = Rig(this)
        val take = rig.understood("a", "one")
        assertFalse(rig.call.respond(Take.Understood("x", "never", listOf("never"))))
        rig.call.close()
        assertFalse(rig.call.respond(take))
    }

    @Test
    fun aBlockOfAnOddSizeIsIgnored() = runTest {
        val rig = Rig(this)
        rig.start()
        rig.call.audio(ByteArray(3))
        runCurrent()
        rig.server.hear("a", "still there")
        assertIs<Take.Understood>(rig.end().await())
        assertTrue(rig.events.none { it is CallEvent.Closed })
    }

    @Test
    fun aFailureInsideTheCallClosesItAndNobodyWaits() = runTest {
        val rig = Rig(this)
        rig.start()
        rig.server.onCommand = { error("broken") }
        val result = rig.end()
        rig.pass(1000)
        assertTrue(result.isCompleted)
        assertEquals(Take.Unavailable, result.await())
        assertTrue(rig.bridges.single().closed)
        rig.call.close()
    }

    @Test
    fun aFatalErrorKeepsItsCategoryOnly() = runTest {
        val sentences = mapOf(
            "Voice provider rejected a request" to Refusal.REQUEST_REFUSED,
            "Call authorization expired" to Refusal.EXPIRED,
            "Call session expired. Start a new call." to Refusal.EXPIRED,
            "Call permission revoked" to Refusal.EXPIRED,
            "Voice provider connection closed" to Refusal.PROVIDER_LOST,
            "something else" to Refusal.OTHER,
        )
        for ((sentence, refusal) in sentences) {
            val rig = Rig(this)
            rig.start()
            rig.server.emit(event("bridge.error") { put("message", sentence) })
            runCurrent()
            val cause = assertIs<BridgeFailed>(rig.events.filterIsInstance<CallEvent.Closed>().single().cause)
            assertEquals(refusal, cause.refusal, sentence)
            assertTrue(sentence !in cause.message.orEmpty())
        }
    }

    @Test
    fun theConversationLeavesBeforeTheVoiceKeptDuringTheOpening() = runTest {
        val rig = Rig(this)
        rig.context = listOf(Line("user", "earlier"))
        val gate = CompletableDeferred<Unit>().also { rig.gate = it }
        rig.start()
        gate.complete(Unit)
        runCurrent()
        assertEquals("bridge.context", rig.server.received.first().kind())
    }

    @Test
    fun aResultThatIsNotToBeSpokenAsksNothing() = runTest {
        val rig = Rig(this)
        rig.call.respond(rig.understood("a", "question"))
        runCurrent()
        rig.server.created("r1", "input_item_id" to "a")
        rig.server.delegate("r1", "call-1", "look it up")
        runCurrent()
        rig.call.result("call-1", "completed", "found", speak = false)
        rig.server.done("r1")
        runCurrent()
        assertEquals(listOf("bridge.respond", "bridge.result"), rig.sent.map { it.kind() })
        rig.clean()
    }

    @Test
    fun aGestureAloneIsFollowedByARequestToGoOn() = runTest {
        val rig = Rig(this)
        rig.call.respond(rig.understood("a", "wave"))
        runCurrent()
        rig.server.created("r1", "input_item_id" to "a")
        rig.server.gesture("r1", "gesture-1")
        rig.server.done("r1")
        runCurrent()
        assertEquals(
            listOf("bridge.respond", "bridge.animation.result", "bridge.animation.respond"),
            rig.sent.map { it.kind() },
        )
        assertTrue(rig.events.filterIsInstance<CallEvent.ResponseDone>().single().continues)
        rig.clean()
    }

    private fun Rig.lost() = events.filterIsInstance<CallEvent.Closed>().map { (it.cause as BridgeFailed).loss }

    @Test
    fun theOpeningTakes25SecondsAtMost() = runTest {
        val rig = Rig(this)
        rig.gate = CompletableDeferred()
        rig.start()
        rig.pass(24_900)
        assertTrue(rig.lost().isEmpty())
        rig.pass(100)
        assertEquals(listOf(Loss.TIMEOUT), rig.lost())
        assertTrue(rig.bridges.single().closed)
    }

    @Test
    fun theRetriesShareTheSame25Seconds() = runTest {
        val rig = Rig(this, BridgeFailed(), BridgeFailed())
        rig.start()
        rig.pass(2_000)
        rig.gate = CompletableDeferred()
        rig.pass(22_900)
        assertTrue(rig.lost().isEmpty())
        rig.pass(100)
        assertEquals(3, rig.bridges.size)
        assertEquals(1, rig.lost().size)
        assertTrue(rig.bridges.all { it.closed })
    }

    @Test
    fun aSilentServerIsANetworkLossAndALateTranscriptionATimeout() = runTest {
        val silent = Rig(this)
        silent.start()
        silent.server.answersPings = false
        silent.pass(46_000)
        assertEquals(listOf(Loss.NETWORK), silent.lost())
        val slow = Rig(this)
        slow.start()
        slow.server.started("a")
        slow.end()
        slow.pass(15_000)
        assertEquals(listOf(Loss.TIMEOUT), slow.lost())
    }

    @Test
    fun aFatalErrorIsARefusalAndABrokenEventAProtocolLoss() = runTest {
        val refused = Rig(this)
        refused.start()
        refused.server.emit(event("bridge.error"))
        runCurrent()
        assertEquals(listOf(Loss.REFUSED), refused.lost())
        val broken = Rig(this)
        broken.start()
        broken.server.emit(event("input_audio_buffer.speech_started"))
        runCurrent()
        assertEquals(listOf(Loss.PROTOCOL), broken.lost())
    }

    @Test
    fun discardBehindASentTakeForgetsOnlyTheNewOne() = runTest {
        val rig = Rig(this)
        rig.start()
        rig.server.started("a")
        rig.server.stopped("a")
        val first = rig.end()
        rig.call.startTake()
        rig.say(2)
        assertFalse(rig.call.discard())
        assertFalse(rig.bridges.single().closed)
        rig.server.transcribed("a", "first")
        rig.pass(1_000)
        assertEquals("first", assertIs<Take.Understood>(first.await()).text)
        assertEquals(0, rig.server.bytesOf(2))
    }

    @Test
    fun discardOfASentTakeThatWaitsBehindAnotherForgetsItToo() = runTest {
        val rig = Rig(this)
        rig.start()
        rig.server.started("a")
        rig.server.stopped("a")
        val first = rig.end()
        rig.call.startTake()
        rig.say(2)
        val second = rig.end()
        assertFalse(rig.call.discard())
        assertEquals(Take.Unavailable, second.await())
        rig.server.transcribed("a", "first")
        rig.pass(1_000)
        assertIs<Take.Understood>(first.await())
        assertEquals(0, rig.server.bytesOf(2))
    }

    @Test
    fun discardWithoutAnEarlierTakeClosesTheCall() = runTest {
        val rig = Rig(this)
        rig.start()
        assertTrue(rig.call.discard())
        assertTrue(rig.bridges.single().closed)
    }

    @Test
    fun aRefusalThatWillNotChangeIsNotTriedAgain() = runTest {
        for (refusal in listOf(Refusal.DISABLED, Refusal.NOT_ALLOWED, Refusal.MODEL, Refusal.SETUP)) {
            val rig = Rig(this, BridgeFailed(refusal = refusal))
            rig.start()
            delay(10_000)
            assertEquals(1, rig.bridges.size, refusal.name)
            assertTrue(rig.events.any { it is CallEvent.Closed })
        }
    }
}
