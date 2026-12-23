@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package relay.call

import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import relay.account.MemoryStore
import relay.account.Session
import relay.account.Stored
import relay.link.Failure
import relay.webui.FakeWebUi
import relay.webui.WebUi

private class FakeSpeaker : Speaker {
    var queued = 0L
    var played = 0L
    var stops = 0
    override val idle = MutableSharedFlow<Unit>(extraBufferCapacity = 100)

    override fun play(pcm24k: ByteArray) {
        queued += pcm24k.size / 2
    }

    override fun stop() {
        stops++
        queued = played
    }

    override fun playedSamples() = played

    /** [millis] of the queued sound are heard. */
    fun hear(millis: Int) {
        played = minOf(queued, played + millis * 24L)
    }

    fun finish() {
        played = queued
        idle.tryEmit(Unit)
    }
}

class DelegationTest {
    private val server = MockWebServer()
    private val fake = FakeWebUi()

    @BeforeTest
    fun start() {
        server.dispatcher = fake
        server.start()
    }

    @AfterTest
    fun stop() = server.close()

    private inner class Rig(val test: TestScope, chatId: String? = null) {
        val bridges = mutableListOf<FakeBridge>()
        val speaker = FakeSpeaker()
        private var ids = 0
        private var items = 0
        private val clock = object : Clock() {
            override fun instant(): Instant = Instant.ofEpochMilli(test.testScheduler.currentTime)
            override fun getZone(): ZoneId = ZoneOffset.UTC
            override fun withZone(zone: ZoneId): Clock = this
        }
        private val http = OkHttpClient()
        private val address = this@DelegationTest.server.url("/").toString().trimEnd('/')
        private val web = WebUi(
            Session(MemoryStore(Stored(address, "s", "access", 4_102_444_800, "refresh")), http, clock),
            http,
            clock,
            { "w${++ids}" },
            StandardTestDispatcher(test.testScheduler),
        )
        val call: Call = Call(
            test.backgroundScope,
            clock,
            { FakeBridge().also { bridges += it } },
            { Auth("https://example.invalid", "token", "m") },
            { conversation.context() },
        )
        val conversation: Conversation =
            Conversation(test.backgroundScope, call, web, speaker, { "m" }, { "c${++ids}" }, chatId)

        val server get() = bridges.last().server
        fun sent(type: String) = bridges.flatMap { it.server.received }.filter { it.kind() == type }
        fun run() = test.runCurrent()
        fun pass(millis: Long) {
            test.advanceTimeBy(millis)
            test.runCurrent()
        }

        /** What [Conversation.take] reports, as it comes. */
        inner class Turn(val item: String, val events: MutableList<TurnEvent>) {
            var closed = false
            val answers get() = events.filterIsInstance<TurnEvent.Answer>().map { it.text }
            val failures get() = events.filterIsInstance<TurnEvent.Failed>().map { it.failure }
            val spoken get() = events.filterIsInstance<TurnEvent.Spoken>().map { it.on }
        }

        /** `start`, speech, `send`, then the take is given to the conversation. */
        suspend fun ask(text: String): Turn {
            val item = "i${++items}"
            call.startTake()
            call.audio(ByteArray(6400) { 1 })
            run()
            server.hear(item, text)
            run()
            val take = test.backgroundScope.async { call.endTake() }.await() as Take.Understood
            val turn = Turn(item, mutableListOf())
            val flow = conversation.take(take)
            test.backgroundScope.launch {
                flow.collect { turn.events += it }
                turn.closed = true
            }
            run()
            return turn
        }

        fun answers(turn: Turn, response: String, text: String, millis: Int = 100) {
            server.created(response, "input_item_id" to turn.item)
            server.speak(response, text, millis)
            server.done(response)
            run()
        }

        fun delegates(turn: Turn, response: String, callId: String, speech: String? = null) {
            server.created(response, "input_item_id" to turn.item)
            if (speech != null) server.speak(response, speech)
            server.delegate(response, callId, "the voice's own words")
            server.done(response)
            run()
            speaker.finish()
            run()
        }

        fun results() = sent("bridge.result").map { it.value("call_id") to it.value("status") }

        fun clean() = assertEquals(emptyList(), bridges.flatMap { it.server.refused })
    }

    private fun voice(id: String) = fake.message(id).getValue("meta").jsonObject.getValue("voice").jsonObject
    private fun speech(id: String) = voice(id).getValue("speech").jsonArray.map { it.jsonObject }
    private fun JsonObject.str(name: String) = (get(name) as? JsonPrimitive)?.content

    @Test
    fun aVoiceAnswerIsWrittenAfterItsQuestionWithTheVoiceModel() = runTest {
        val rig = Rig(this)
        val turn = rig.ask("Why?")
        val question = fake.messages().single()
        assertEquals("Why?", question.str("content"))
        assertEquals(turn.item, voice(question.str("id")!!).str("input_item_id"))
        assertEquals(listOf<TurnEvent>(TurnEvent.Current("chat1", "New Chat")), turn.events.take(1))
        assertEquals(listOf("bridge.respond"), rig.sent("bridge.respond").map { it.kind() })
        rig.answers(turn, "r1", "Because.")
        val reply = fake.messages().last()
        assertEquals("Because.", reply.str("content"))
        assertEquals("voice-model", reply.str("model"))
        assertEquals(question.str("id"), reply.str("parentId"))
        assertEquals("false", speech(reply.str("id")!!).single().str("interrupted"))
        assertEquals(listOf("Because."), turn.answers)
        assertEquals(listOf(true), turn.spoken)
        rig.speaker.finish()
        rig.run()
        assertEquals(listOf(true, false), turn.spoken)
        assertTrue(turn.closed)
        // The title comes in the background, and the voice knows the conversation.
        assertTrue(TurnEvent.Current("chat1", "Sky") in turn.events)
        assertEquals(listOf("user", "assistant"), rig.conversation.context().map { it.role })
        rig.clean()
    }

    @Test
    fun theTitleDoesNotDelayTheAnswerAndItsFailureIsIgnored() = runTest {
        fake.failing += "/api/v1/system_model/"
        val rig = Rig(this)
        val turn = rig.ask("Why?")
        rig.answers(turn, "r1", "Because.")
        assertEquals(listOf("Because."), turn.answers)
        assertEquals(emptyList(), turn.failures)
    }

    @Test
    fun aDelegatedRequestSubmitsTheTakeAndSaysTheResultAfterTheAnswer() = runTest {
        val rig = Rig(this)
        val turn = rig.ask("What is the weather?")
        rig.delegates(turn, "r1", "call-1", speech = "Let me look.")
        assertEquals(listOf("What is the weather?"), fake.asked)
        assertTrue(TurnEvent.Working in turn.events)
        val answer = fake.messages().last().str("id")!!
        assertEquals("Let me look.", speech(answer).single().str("transcript"))
        fake.finish(answer, "Sunny.")
        rig.pass(1_000)
        assertEquals(listOf("Sunny."), turn.answers, "the answer does not wait for the voice")
        assertEquals("Sunny.", rig.sent("bridge.result").single().str("answer"))
        assertEquals("call-1", rig.sent("bridge.respond").last().str("call_id"))
        rig.server.created("r2", "call_id" to "call-1")
        rig.server.speak("r2", "It is sunny.")
        rig.server.done("r2")
        rig.run()
        rig.speaker.finish()
        rig.run()
        assertEquals(listOf("Let me look.", "It is sunny."), speech(answer).map { it.str("transcript") })
        assertTrue(turn.closed)
        assertEquals(listOf(true, false, true, false), turn.spoken)
        assertEquals(2, fake.messages().size, "the voice of a delegated turn adds no message")
        rig.clean()
    }

    @Test
    fun aSecondFunctionCallForTheSameTakeIsCancelled() = runTest {
        val rig = Rig(this)
        val turn = rig.ask("Do it")
        rig.server.created("r1", "input_item_id" to turn.item)
        rig.server.delegate("r1", "call-1", "a")
        rig.server.delegate("r1", "call-2", "b")
        rig.run()
        assertEquals(listOf("call-2" to "cancelled"), rig.results())
        assertEquals(listOf("Do it"), fake.asked)
        rig.clean()
    }

    @Test
    fun aGestureIsUnavailable() = runTest {
        val rig = Rig(this)
        val turn = rig.ask("Wave")
        rig.server.created("r1", "input_item_id" to turn.item)
        rig.server.gesture("r1", "g")
        rig.run()
        assertEquals("unavailable", rig.sent("bridge.animation.result").single().str("status"))
    }

    @Test
    fun aQuestionThatCannotBeWrittenFailsAndNothingIsAsked() = runTest {
        fake.failing += "/api/v1/chats/new"
        val rig = Rig(this)
        val turn = rig.ask("Why?")
        assertEquals(listOf(Failure.ModelFailed), turn.failures)
        assertTrue(rig.sent("bridge.respond").isEmpty())
        assertTrue(turn.closed)
    }

    @Test
    fun aVoiceAnswerThatCannotBeWrittenIsNotReportedAsAnswered() = runTest {
        val rig = Rig(this)
        val turn = rig.ask("Why?")
        fake.failing += "/api/v1/chats/chat1"
        rig.answers(turn, "r1", "Because.")
        assertEquals(emptyList(), turn.answers)
        assertEquals(listOf(Failure.ModelFailed), turn.failures)
    }

    @Test
    fun theNextResponseWaitsForTheSoundToBePlayed() = runTest {
        val rig = Rig(this, chatId = "chat1")
        fake.seed("chat1")
        val turn = rig.ask("one")
        rig.server.created("r1", "input_item_id" to turn.item)
        rig.server.speak("r1", "answer", 500)
        rig.server.done("r1")
        rig.run()
        rig.call.announce("working")
        rig.run()
        assertTrue(rig.sent("bridge.status").isEmpty())
        rig.speaker.finish()
        rig.run()
        assertEquals(1, rig.sent("bridge.status").size)
    }

    @Test
    fun soundAlreadyPlayedAtTheEndOfTheResponseFreesTheQueueAtOnce() = runTest {
        val rig = Rig(this)
        val turn = rig.ask("one")
        rig.server.created("r1", "input_item_id" to turn.item)
        rig.server.speak("r1", "answer", 100)
        rig.run()
        rig.speaker.hear(100)
        rig.server.done("r1")
        rig.run()
        rig.call.announce("working")
        rig.run()
        assertEquals(1, rig.sent("bridge.status").size)
        assertEquals(listOf(true, false), turn.spoken)
    }

    @Test
    fun muteStopsTheSoundAndKeepsTheResponseWhichStillGetsWritten() = runTest {
        val rig = Rig(this)
        val turn = rig.ask("one")
        rig.server.created("r1", "input_item_id" to turn.item)
        rig.server.speak("r1", "long", 500)
        rig.run()
        rig.conversation.mute()
        rig.run()
        assertEquals(1, rig.speaker.stops)
        val queued = rig.speaker.queued
        rig.server.speak("r1", "longer", 500)
        rig.server.done("r1")
        rig.run()
        assertEquals(queued, rig.speaker.queued)
        assertTrue(rig.sent("response.cancel").isEmpty())
        assertEquals("longer", fake.messages().last().str("content"))
        assertEquals(listOf(true, false), turn.spoken)
        assertTrue(turn.closed)
        rig.call.announce("working")
        rig.run()
        assertEquals(1, rig.sent("bridge.status").size, "playbackIdle was reported")
        rig.clean()
    }

    @Test
    fun muteThenStartCancelsTruncatesAndWritesTheReplyAsInterrupted() = runTest {
        val rig = Rig(this)
        val turn = rig.ask("one")
        rig.server.created("r1", "input_item_id" to turn.item)
        rig.server.speak("r1", "long", 500)
        rig.run()
        rig.speaker.hear(200)
        rig.conversation.mute()
        rig.conversation.interrupt()
        rig.run()
        assertEquals("r1", rig.sent("response.cancel").single().str("response_id"))
        assertEquals("200", rig.sent("conversation.item.truncate").single().str("audio_end_ms"))
        rig.server.done("r1", "cancelled")
        rig.run()
        val reply = fake.messages().last()
        assertEquals("long", reply.str("content"))
        assertEquals("true", speech(reply.str("id")!!).single().str("interrupted"))
        val next = rig.ask("two")
        rig.answers(next, "r2", "Second.")
        assertEquals(listOf("Second."), next.answers)
        assertEquals(listOf("one", "long", "two", "Second."), fake.messages().map { it.str("content") })
        rig.clean()
    }

    @Test
    fun aReplyAlreadyWrittenAndCutWhilePlayingIsMarkedInterrupted() = runTest {
        val rig = Rig(this)
        val turn = rig.ask("one")
        rig.answers(turn, "r1", "Because.", 500)
        rig.conversation.mute()
        rig.conversation.interrupt()
        rig.run()
        assertEquals("true", speech(fake.messages().last().str("id")!!).single().str("interrupted"))
        assertTrue(turn.closed)
    }

    private suspend fun Rig.working(text: String = "one", callId: String = "call-1"): Pair<Rig.Turn, String> {
        val turn = ask(text)
        delegates(turn, "r-$callId", callId)
        return turn to fake.messages().last().str("id")!!
    }

    @Test
    fun aNewDelegationStopsTheOldWorkEvenDuringATool() = runTest {
        val rig = Rig(this)
        val (first, old) = rig.working()
        fake.tool(old, "completed")
        rig.pass(1_000)
        rig.conversation.interrupt()
        val (second, new) = rig.working("two", "call-2")
        rig.pass(2_000)
        assertEquals(1, fake.cancels)
        assertEquals("cancelled", rig.results().first { it.first == "call-1" }.second)
        assertEquals(listOf("one", "two"), fake.asked)
        fake.finish(new, "Done.")
        rig.pass(3_000)
        assertEquals(listOf("Done."), second.answers)
        assertEquals(emptyList(), first.answers)
        assertEquals("true", voice(old).str("superseded"))
        rig.clean()
    }

    @Test
    fun aStopThatIsNotConfirmedFailsTheNewRequest() = runTest {
        val rig = Rig(this)
        val (first, old) = rig.working()
        fake.cancelWorks = false
        rig.conversation.interrupt()
        val (second, _) = rig.working("two", "call-2")
        rig.pass(16_000)
        assertEquals(listOf(Failure.ModelFailed), second.failures)
        assertEquals("failed", rig.results().single().second)
        assertEquals(listOf("one"), fake.asked)
        fake.finish(old, "Late.")
        rig.pass(3_000)
        assertEquals(listOf("Late."), first.answers, "the old work is still followed")
    }

    @Test
    fun whenTheVoiceAnswersAloneTheOldWorkGoesOnAndIsNotSaid() = runTest {
        val rig = Rig(this)
        val (first, old) = rig.working()
        rig.conversation.interrupt()
        val second = rig.ask("thanks")
        rig.answers(second, "r2", "You are welcome.")
        rig.speaker.finish()
        fake.finish(old, "Result.")
        rig.pass(3_000)
        assertEquals(0, fake.cancels)
        assertEquals(listOf("Result."), first.answers)
        assertEquals("completed", rig.results().single().second)
        assertTrue(rig.sent("bridge.respond").none { "call_id" in it }, "the old result is not said")
        assertTrue(first.closed)
        rig.clean()
    }

    @Test
    fun anAnswerFromAnotherPageIsLeftAlone() = runTest {
        fake.seed("chat1", busy = true)
        val rig = Rig(this, chatId = "chat1")
        val turn = rig.ask("one")
        rig.delegates(turn, "r1", "call-1")
        assertEquals(listOf(Failure.ModelFailed), turn.failures)
        assertEquals("deferred", rig.results().single().second)
        assertTrue("Nothing was submitted" in rig.sent("bridge.result").single().str("answer")!!)
        assertEquals(0, fake.cancels)
        assertEquals(emptyList(), fake.asked)
        rig.clean()
    }

    @Test
    fun anApprovalIsReportedAnnouncedAndTheFollowUpGoesOn() = runTest {
        val rig = Rig(this)
        val (turn, answer) = rig.working()
        fake.tool(answer, "pending")
        rig.pass(3_000)
        assertEquals(1, turn.events.count { it == TurnEvent.Approval })
        assertEquals("approval", rig.sent("bridge.status").single().str("status"))
        fake.finish(answer, "Approved.")
        rig.pass(3_000)
        assertEquals(listOf("Approved."), turn.answers)
    }

    @Test
    fun aFailedWorkIsReportedAsSuch() = runTest {
        val rig = Rig(this)
        val (turn, answer) = rig.working()
        fake.stall(answer)
        rig.pass(3_000)
        assertEquals(listOf(Failure.ModelFailed), turn.failures)
        assertEquals("failed", rig.results().single().second)
        rig.server.created("r2", "call_id" to "call-1")
        rig.server.done("r2")
        rig.run()
        assertTrue(turn.closed)
    }

    @Test
    fun aCallLostDuringTheWorkStillBringsTheAnswerWithoutVoice() = runTest {
        val rig = Rig(this)
        val (turn, answer) = rig.working()
        rig.bridges.single().lose(BridgeFailed(1006))
        rig.run()
        fake.finish(answer, "Still here.")
        rig.pass(3_000)
        assertEquals(listOf("Still here."), turn.answers)
        assertEquals(emptyList(), turn.failures)
        assertTrue(turn.closed)
    }

    @Test
    fun aCallLostBeforeTheVoiceAnsweredFails() = runTest {
        val rig = Rig(this)
        val turn = rig.ask("one")
        rig.bridges.single().lose(BridgeFailed(1006))
        rig.run()
        assertEquals(listOf(Failure.VoiceUnavailable), turn.failures)
        assertTrue(turn.closed)
    }

    @Test
    fun anotherConversationStartsWithItsOwnContext() = runTest {
        fake.seed("chat1")
        val rig = Rig(this, chatId = "chat1")
        rig.run()
        assertEquals(listOf("Earlier"), rig.conversation.context().map { it.content })
        rig.conversation.select(null)
        rig.run()
        assertNull(rig.conversation.chatId)
        assertEquals(emptyList(), rig.conversation.context())
    }

    @Test
    fun noTextOfTheConversationShowsInAnEvent() {
        assertEquals("Answer", TurnEvent.Answer("secret").toString())
        assertEquals("Current", TurnEvent.Current("id", "secret").toString())
    }
}
