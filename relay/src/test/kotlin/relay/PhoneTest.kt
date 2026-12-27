@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package relay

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
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import relay.account.MemoryStore
import relay.account.Session
import relay.account.SessionExpired
import relay.account.Stored
import relay.account.reply
import relay.call.Auth
import relay.call.BridgeFailed
import relay.call.Call
import relay.call.Conversation
import relay.call.FakeBridge
import relay.call.Speaker
import relay.call.kind
import relay.call.value
import relay.link.Failure
import relay.link.FromPhone
import relay.link.Message
import relay.link.Outcome
import relay.link.ToPhone
import relay.webui.Change
import relay.webui.FakeWebUi
import relay.webui.LiveEvent
import relay.webui.WebUi

/** 2026-12-23 12:00 UTC: the virtual time starts there. */
private const val START = 1_798_027_200_000L

private class Sounds : Speaker {
    var queued = 0L
    var played = 0L
    var total = 0L
    var stops = 0
    var broken = false
    override var available = true
    override val idle = MutableSharedFlow<Unit>(extraBufferCapacity = 100)

    override fun play(pcm24k: ByteArray) {
        check(!broken)
        queued += pcm24k.size / 2
        total += pcm24k.size / 2
    }

    override fun stop() {
        stops++
        queued = played
    }

    override fun playedSamples() = played

    fun finish() {
        played = queued
        idle.tryEmit(Unit)
    }
}

private class Listed(val fake: FakeWebUi) : Dispatcher() {
    var chats = """[]"""
    var broken = false

    override fun dispatch(request: RecordedRequest): MockResponse =
        if (request.target.startsWith("/api/v1/chats/?")) {
            if (broken) reply("{}", 500) else reply(chats)
        } else {
            fake.dispatch(request)
        }
}

/** An `ask_user` call with one question for each list of choices. */
private fun request(vararg labels: List<String>): String {
    val questions = labels.indices.joinToString(prefix = """{"questions":[""", postfix = "]}") { index ->
        val options = labels[index].joinToString { """{"label":"$it"}""" }
        """{"id":"q$index","question":"How?","allow_other":false,"options":[$options]}"""
    }
    return """{"type":"function_call","call_id":"q","name":"ask_user","status":"pending","arguments":${JsonPrimitive(questions)}}"""
}

class PhoneTest {
    private val server = MockWebServer()
    private val fake = FakeWebUi()
    private val listed = Listed(fake)

    /** Samples that the speaker already played when the phone is made. */
    private var used = 0L

    @BeforeTest
    fun start() {
        server.dispatcher = listed
        server.start()
    }

    @AfterTest
    fun stop() = server.close()

    private inner class Rig(val test: TestScope) {
        val bridges = mutableListOf<FakeBridge>()
        val speaker = Sounds().also {
            it.queued = used
            it.played = used
        }
        var openFailure: Exception? = null
        var authFailure: Exception? = null
        var ends: () -> Instant? = { null }
        var jump = 0L
        var idle = 20.seconds
        /** Time that passed while the processor was stopped: no delay saw it. */
        var slept = 0L
        val events = MutableSharedFlow<LiveEvent>(extraBufferCapacity = 64)
        var onTicks: () -> Unit = {}
        val conversationJob = kotlinx.coroutines.Job(test.backgroundScope.coroutineContext[kotlinx.coroutines.Job])
        val heard = mutableListOf<FromPhone>()
        lateinit var talk: Talk
        val cues = mutableListOf<Cue>()
        private var ids = 0
        private var items = 0
        val clock = object : Clock() {
            override fun instant(): Instant = Instant.ofEpochMilli(START + jump + test.testScheduler.currentTime)
            override fun getZone(): ZoneId = ZoneOffset.UTC
            override fun withZone(zone: ZoneId): Clock = this
        }
        private val steady = object : Clock() {
            override fun instant(): Instant = Instant.ofEpochMilli(START + test.testScheduler.currentTime)
            override fun getZone(): ZoneId = ZoneOffset.UTC
            override fun withZone(zone: ZoneId): Clock = this
        }
        private val http = OkHttpClient()
        private val address = this@PhoneTest.server.url("/").toString().trimEnd('/')
        private val web = WebUi(
            Session(MemoryStore(Stored(address, "s", "access", 4_102_444_800, "refresh")), http, clock),
            http,
            clock,
            { "w${++ids}" },
            StandardTestDispatcher(test.testScheduler),
        )
        val phone = Phone(
            test.backgroundScope,
            { out, onCall ->
                lateinit var conversation: Conversation
                val call = Call(
                    test.backgroundScope,
                    steady,
                    { FakeBridge(openFailure).also { bridges += it } },
                    { authFailure?.let { throw it }; Auth("https://example.invalid", "token", "m") },
                    { conversation.context() },
                )
                conversation = Conversation(kotlinx.coroutines.CoroutineScope(test.backgroundScope.coroutineContext + conversationJob), call, web, out, { "m" }, { "c${++ids}" }, onCall = onCall)
                Talk(call, conversation).also { talk = it }
            },
            web,
            speaker,
            clock,
            ZoneOffset.UTC,
            "Pixel",
            ticks = { onTicks(); test.testScheduler.currentTime + slept },
            alerts = { tell, talking, onAlert ->
                Alerts(
                    test.backgroundScope, web, clock, tell, talking, onAlert = onAlert, run = "a",
                    seen = object : Seen {
                        override var at: Long? = null
                    },
                )
            },
            idleAfter = { idle },
            accessEnds = { ends() },
            onCue = { cues += it },
        )

        init {
            test.backgroundScope.launch { phone.messages.collect { heard += it } }
            test.backgroundScope.launch { phone.alerts.follow(events) }
        }

        val server get() = bridges.last().server
        fun run() = test.runCurrent()
        fun pass(millis: Long) {
            test.advanceTimeBy(millis)
            test.runCurrent()
        }
        fun sent(type: String) = bridges.flatMap { it.server.received }.filter { it.kind() == type }

        lateinit var link: Link

        fun connect(session: String = "s1") {
            link = phone.connected(session)
            run()
        }

        fun send(message: ToPhone) {
            phone.receive(link, message)
            run()
        }

        /** What was said since the last call. */
        fun take(): List<FromPhone> = heard.toList().also { heard.clear() }
        inline fun <reified T : FromPhone> all() = heard.filterIsInstance<T>()
        val closed get() = all<FromPhone.CallClosed>().map { it.turn.toInt() }
        val answers get() = all<FromPhone.Answer>().map { it.turn.toInt() to it.text }
        val failures get() = all<FromPhone.Failed>().map { it.turn.toInt() to it.failure }
        val speaking get() = all<FromPhone.Speaking>().map { it.turn.toInt() to it.on }

        /** `start`, a voice heard by the server, `send`. Returns the input item. */
        fun ask(turn: Int, text: String? = "Why?"): String {
            val item = "i${++items}"
            send(ToPhone.Start(turn.toUInt()))
            phone.audio(link, turn, ByteArray(6400) { 1 })
            run()
            if (text != null) server.hear(item, text)
            run()
            send(ToPhone.Send(turn.toUInt()))
            pass(2_000)
            return item
        }

        fun answer(item: String, text: String = "Because.", id: String = "r-$item", millis: Int = 100) {
            server.created(id, "input_item_id" to item)
            server.speak(id, text, millis)
            server.done(id)
            run()
        }

        /** A question blocks chat `c1`: the badge gets the alert `a1`. */
        fun blocked(vararg labels: List<String> = arrayOf(listOf("Train", "Car"))) {
            fake.block("c1", request(*labels))
            events.tryEmit(LiveEvent.Changed("c1", null, Change.BLOCKED))
            pass(2_000)
        }

        /** `dictate`, a voice heard by the server unless [text] is null, `send`. */
        fun dictate(turn: Int, text: String? = "Train", question: Int = 0) {
            send(ToPhone.Dictate(turn.toUInt(), "a1", question))
            phone.audio(link, turn, ByteArray(6400) { 1 })
            run()
            if (text != null) server.hear("i${++items}", text)
            run()
            send(ToPhone.Send(turn.toUInt()))
            pass(2_000)
        }

        val results get() = all<FromPhone.AlertResult>().map { it.outcome }

        fun exchange(turn: Int, text: String = "Because.") {
            answer(ask(turn), text)
            speaker.finish()
            run()
        }

        /** The voice hands the request to the chat model. Returns the id of its message. */
        fun delegate(item: String, chat: String = "chat1"): String {
            server.created("d-$item", "input_item_id" to item)
            server.delegate("d-$item", "call-$item", "x")
            server.done("d-$item")
            pass(1_000)
            return fake.messages(chat).last()["id"].toString().trim('"')
        }
    }

    private fun phoneTest(body: Rig.() -> Unit) = runTest {
        val rig = Rig(this)
        rig.body()
        assertEquals(emptyList(), rig.bridges.flatMap { it.server.refused })
    }

    @Test
    fun theLinkComesUpWithTheData() {
        listed.chats = """[{"id":"a","title":"Sky","updated_at":${START / 1000}}]"""
        phoneTest {
            connect()
            pass(100)
            val first = heard.take(5)
            assertEquals(FromPhone.Link(true), first[0])
            assertEquals(FromPhone.Phone("Pixel", false), first[1])
            assertEquals(FromPhone.Current(null, "Nouvelle conversation"), first[2])
            assertTrue(first[3] is FromPhone.Conversations && first[4] is FromPhone.Messages)
            assertEquals(
                listOf(relay.link.Conversation("a", "Sky", "Aujourd'hui")),
                all<FromPhone.Conversations>().last().items,
            )
        }
    }

    @Test
    fun aQuestionIsUnderstoodBeforeItIsWrittenThenAnswered() = phoneTest {
        connect()
        val item = ask(1)
        val understood = heard.indexOfFirst { it is FromPhone.Understood }
        assertEquals(FromPhone.Understood(1u, "Why?"), heard[understood])
        assertTrue(heard.drop(understood).any { it is FromPhone.Current && it.id == "chat1" })
        answer(item, "## Title\n\nIt is **blue**, see [here](https://example.invalid).\n```\n# code\n```")
        assertEquals(listOf(1 to "Title\n\nIt is blue, see here.\n# code"), answers)
        assertEquals(listOf(1 to true), speaking)
        speaker.finish()
        run()
        assertEquals(listOf(1 to true, 1 to false), speaking)
        assertEquals(listOf(true, false), all<FromPhone.Messages>().last().items.map(Message::mine))
    }

    @Test
    fun aLongAnswerIsCutBetweenWords() = phoneTest {
        connect()
        answer(ask(1), "word ".repeat(400))
        val answer = all<FromPhone.Answer>().single()
        assertTrue(answer.cut)
        assertEquals("word ".repeat(240).trim(), answer.text)
    }

    @Test
    fun sendWithoutItsStartAndRepeatsDoNothing() = phoneTest {
        connect()
        send(ToPhone.Send(4u))
        assertTrue(bridges.isEmpty())
        send(ToPhone.Start(1u))
        send(ToPhone.Start(1u))
        phone.audio(link, 1, ByteArray(6400) { 1 })
        run()
        server.hear("i1", "Why?")
        send(ToPhone.Send(1u))
        send(ToPhone.Send(1u))
        pass(2_000)
        assertEquals(1, all<FromPhone.Understood>().size)
        assertEquals(1, sent("bridge.respond").size)
    }

    @Test
    fun eachNewStartAndItsSendAreToldOnce() = phoneTest {
        connect()
        send(ToPhone.Start(1u))
        send(ToPhone.Start(1u))
        assertEquals(listOf(Cue.OPEN), cues)
        send(ToPhone.Send(1u))
        send(ToPhone.Send(1u))
        send(ToPhone.Start(1u))
        assertEquals(listOf(Cue.OPEN, Cue.SENT), cues)
        send(ToPhone.Start(2u))
        assertEquals(listOf(Cue.OPEN, Cue.SENT, Cue.OPEN), cues)
    }

    @Test
    fun aDiscardIsToldOnceBeforeOrAfterTheSend() = phoneTest {
        connect()
        send(ToPhone.Start(1u))
        send(ToPhone.Discard(1u))
        send(ToPhone.Discard(1u))
        assertEquals(listOf(Cue.OPEN, Cue.CANCELLED), cues)
        cues.clear()
        send(ToPhone.Start(2u))
        send(ToPhone.Send(2u))
        send(ToPhone.Discard(2u))
        send(ToPhone.Discard(2u))
        assertEquals(listOf(Cue.OPEN, Cue.SENT, Cue.CANCELLED), cues)
    }

    @Test
    fun whatIsNoTakeUnderWayIsNotTold() = phoneTest {
        connect()
        send(ToPhone.Send(4u))
        send(ToPhone.Discard(5u))
        send(ToPhone.Mute(4u))
        assertEquals(emptyList(), cues)
        exchange(1)
        cues.clear()
        send(ToPhone.Mute(1u))
        // Answered: nothing left to cancel.
        send(ToPhone.Discard(1u))
        assertEquals(emptyList(), cues)
    }

    @Test
    fun aFailureIsNotTold() = phoneTest {
        connect()
        ask(1, text = null)
        pass(30_000)
        assertEquals(listOf(Cue.OPEN, Cue.SENT), cues)
    }

    @Test
    fun aTakeAlreadySentIsNotAnnouncedAsOpen() = phoneTest {
        connect()
        // Both waiting before the phone reads the first one.
        phone.receive(link, ToPhone.Start(1u))
        phone.receive(link, ToPhone.Send(1u))
        run()
        assertEquals(listOf(Cue.SENT), cues)
        send(ToPhone.Start(2u))
        assertEquals(listOf(Cue.SENT, Cue.OPEN), cues)
    }

    @Test
    fun aTrialOfTheLinkIsNotTold() = phoneTest {
        link = phone.connected("trial", trial = true)
        send(ToPhone.Start(1u))
        send(ToPhone.Send(1u))
        send(ToPhone.Discard(1u))
        assertEquals(emptyList(), cues)
        connect()
        send(ToPhone.Start(1u))
        assertEquals(listOf(Cue.OPEN), cues)
    }

    @Test
    fun discardWritesNothingAndClosesTheCall() = phoneTest {
        connect()
        send(ToPhone.Start(1u))
        phone.audio(link, 1, ByteArray(6400) { 1 })
        run()
        send(ToPhone.Discard(1u))
        assertEquals(listOf(1), closed)
        assertTrue(bridges.single().closed)
        pass(20_000)
        assertEquals(emptyList(), failures)
        assertTrue(fake.asked.isEmpty() && all<FromPhone.Understood>().isEmpty())
    }

    @Test
    fun discardDuringTheTranscriptionWritesNothing() = phoneTest {
        connect()
        send(ToPhone.Start(1u))
        phone.audio(link, 1, ByteArray(6400) { 1 })
        run()
        server.started("i1")
        send(ToPhone.Send(1u))
        send(ToPhone.Discard(1u))
        pass(20_000)
        assertEquals(listOf(1), closed)
        assertEquals(emptyList(), failures)
        assertTrue(all<FromPhone.Understood>().isEmpty())
        assertEquals(1, bridges.size)
    }

    @Test
    fun selectAndNewConversationCloseTheCall() {
        fake.seed("chat1")
        listed.chats = """[{"id":"chat1","title":"Seeded","updated_at":1}]"""
        phoneTest {
            connect()
            exchange(1)
            send(ToPhone.Select("chat1"))
            pass(100)
            assertEquals(listOf(1), closed)
            assertEquals("Seeded", all<FromPhone.Current>().last().title)
            assertEquals(listOf("Earlier"), all<FromPhone.Messages>().last().items.map { it.text })
            send(ToPhone.Start(2u))
            send(ToPhone.NewConversation)
            assertEquals(listOf(1, 2), closed)
            assertNull(all<FromPhone.Current>().last().id)
            assertTrue(all<FromPhone.Messages>().last().items.isEmpty())
            send(ToPhone.NewConversation)
            assertEquals(listOf(1, 2), closed, "no call, nothing to close")
        }
    }

    @Test
    fun theCallClosesAfterTwentyIdleSecondsNotDuringListeningWorkOrVoice() = phoneTest {
        connect()
        send(ToPhone.Start(1u))
        pass(30_000)
        assertEquals(emptyList(), closed)
        send(ToPhone.Discard(1u))
        take()
        val item = ask(2)
        answer(item, millis = 500)
        pass(30_000)
        assertEquals(emptyList(), closed, "the voice is being said")
        speaker.finish()
        pass(19_000)
        assertEquals(emptyList(), closed)
        pass(1_500)
        assertEquals(listOf(2), closed)
    }

    @Test
    fun anApprovalIsSaidAndDoesNotKeepTheCall() = phoneTest {
        connect()
        val answer = delegate(ask(1))
        fake.tool(answer, "pending")
        pass(3_000)
        assertEquals(1, all<FromPhone.Approval>().size)
        server.created("s", null)
        server.done("s")
        pass(21_000)
        assertEquals(listOf(1), closed)
        fake.finish(answer, "Done.")
        pass(3_000)
        assertEquals(listOf(1 to "Done."), answers)
    }

    @Test
    fun theCurrentConversationIsLeftTenMinutesAfterTheQuestionEvenIfItFailed() = phoneTest {
        connect()
        pass(300_000)
        val answer = delegate(ask(1))
        fake.stall(answer)
        pass(3_000)
        assertEquals(listOf(1 to Failure.ModelFailed), failures)
        server.created("f", "call_id" to "call-i1")
        server.done("f")
        pass(590_000)
        assertEquals("chat1", all<FromPhone.Current>().last().id)
        pass(10_000)
        assertNull(all<FromPhone.Current>().last().id)
        assertEquals(listOf(1), closed)
    }

    @Test
    fun theSameSessionWithinTenSecondsResumesAndShowsTheMissedAnswer() = phoneTest {
        connect()
        val answer = delegate(ask(1))
        phone.lost(link)
        fake.finish(answer, "While away.")
        pass(3_000)
        take()
        connect()
        pass(100)
        assertEquals(FromPhone.Link(true), heard.first())
        assertEquals(emptyList(), answers)
        assertEquals("While away.", all<FromPhone.Messages>().last().items.last().text)
        assertTrue(!bridges.single().closed)
    }

    @Test
    fun aDiscardedTurnIsNeverSaidAgain() = phoneTest {
        connect()
        ask(1, "Why?")
        send(ToPhone.Start(2u))
        send(ToPhone.Discard(2u))
        phone.lost(link)
        pass(1_000)
        take()
        connect()
        assertEquals(emptyList(), answers)
        assertEquals(emptyList(), failures)
    }

    @Test
    fun aVoiceThatEndedWhileAwayIsReported() = phoneTest {
        connect()
        answer(ask(1), millis = 500)
        phone.lost(link)
        speaker.finish()
        pass(1_000)
        take()
        connect()
        assertEquals(listOf(1 to false), speaking)
    }

    @Test
    fun anotherSessionIsARestartedBadge() = phoneTest {
        connect()
        val answer = delegate(ask(1))
        phone.lost(link)
        pass(1_000)
        take()
        connect("s2")
        assertTrue(bridges.single().closed)
        fake.finish(answer, "Old.")
        pass(3_000)
        assertEquals(emptyList(), answers)
        exchange(1)
        assertEquals(listOf(1 to "Because."), answers, "turn numbers start again")
    }

    @Test
    fun theSameSessionAfterTenSecondsIsARestartedBadgeAndTheOpenMicIsDropped() = phoneTest {
        connect()
        send(ToPhone.Start(1u))
        phone.audio(link, 1, ByteArray(6400) { 1 })
        run()
        server.hear("i1", "Why?")
        run()
        phone.lost(link)
        pass(9_000)
        assertTrue(!bridges.single().closed)
        pass(2_000)
        assertTrue(bridges.single().closed)
        take()
        connect()
        send(ToPhone.Send(1u))
        pass(2_000)
        assertTrue(all<FromPhone.Understood>().isEmpty() && fake.asked.isEmpty())
    }

    @Test
    fun aDiscreetOutputNeverSpeaksAndReplaySaysTheAnswerOnce() = phoneTest {
        connect()
        send(ToPhone.Output(ear = false, speaker = false))
        answer(ask(1), millis = 500)
        assertEquals(1, answers.size)
        assertEquals(emptyList(), speaking)
        assertEquals(0L, speaker.total)
        assertTrue(all<FromPhone.Phone>().last().canReplay)
        send(ToPhone.Replay)
        assertEquals(listOf(1 to true), speaking)
        assertEquals(12_000L, speaker.total)
        speaker.finish()
        run()
        assertEquals(listOf(1 to true, 1 to false), speaking)
        assertEquals(12_000L, speaker.total)
        send(ToPhone.NewConversation)
        assertTrue(!all<FromPhone.Phone>().last().canReplay)
        send(ToPhone.Replay)
        assertEquals(12_000L, speaker.total)
    }

    @Test
    fun replayIsNotOfferedWithoutAnAudioOutput() = phoneTest {
        connect()
        send(ToPhone.Output(ear = false, speaker = false))
        answer(ask(1))
        assertTrue(all<FromPhone.Phone>().last().canReplay)
        take()
        speaker.available = false
        pass(600)
        assertEquals(listOf(false), all<FromPhone.Phone>().map { it.canReplay })
        send(ToPhone.Replay)
        assertEquals(0L, speaker.total)
        speaker.available = true
        pass(600)
        assertEquals(listOf(false, true), all<FromPhone.Phone>().map { it.canReplay })
    }

    @Test
    fun replayIsOnlyOfferedWithoutEarphonesAndSpeaker() = phoneTest {
        connect()
        exchange(1)
        assertTrue(all<FromPhone.Phone>().none { it.canReplay })
        send(ToPhone.Replay)
        assertEquals(4_800L / 2, speaker.total)
        send(ToPhone.Output(ear = false, speaker = true))
        exchange(2)
        assertEquals(listOf(1 to true, 1 to false, 2 to true, 2 to false), speaking)
    }

    @Test
    fun aPhoneMadeOnAUsedSpeakerReplaysToItsEnd() {
        used = 1_000_000
        phoneTest {
            connect()
            send(ToPhone.Output(ear = false, speaker = false))
            answer(ask(1))
            take()
            send(ToPhone.Replay)
            // The end of something else: the replay is not heard yet.
            speaker.idle.tryEmit(Unit)
            run()
            assertEquals(listOf(1 to true), speaking)
            speaker.finish()
            run()
            assertEquals(listOf(1 to true, 1 to false), speaking)
        }
    }

    @Test
    fun goingDiscreetCutsTheVoice() = phoneTest {
        connect()
        answer(ask(1), millis = 500)
        send(ToPhone.Output(ear = false, speaker = false))
        assertEquals(1, speaker.stops)
        assertEquals(listOf(1 to true, 1 to false), speaking)
        exchange(2)
        assertEquals(1, all<FromPhone.Answer>().count { it.turn == 2u })
    }

    @Test
    fun outputDiscreetStopsTheVoiceAtOnce() = phoneTest {
        connect()
        val item = ask(1)
        server.created("r", "input_item_id" to item)
        server.speak("r", "Because.", 500)
        run()
        val heardBefore = speaker.total
        assertTrue(heardBefore > 0)
        phone.output(true)
        // Before the queue of the phone moves.
        assertEquals(1, speaker.stops)
        server.speak("r", "And so on.", 500)
        run()
        assertEquals(heardBefore, speaker.total)
        assertEquals(listOf(1 to true, 1 to false), speaking)
    }

    @Test
    fun outputDiscreetStopsAReplayQueuedBeforeIt() = phoneTest {
        connect()
        exchange(1)
        take()
        // `Replay` queues the replay behind this `Mute`, during which the output changes: the replay
        // then starts in discreet mode, before the badge is told of the switch.
        phone.receive(link, ToPhone.Replay)
        phone.receive(link, ToPhone.Mute(9u))
        onTicks = {
            onTicks = {}
            phone.output(true)
        }
        run()
        // Once for the switch, once for the replay that started after it.
        assertEquals(2, speaker.stops)
        assertEquals(speaker.played, speaker.queued)
        assertEquals(listOf(1 to true, 1 to false), speaking)
    }

    @Test
    fun idleDelayIsReadAgain() = phoneTest {
        connect()
        exchange(1)
        idle = 40.seconds
        pass(25_000)
        assertEquals(emptyList(), closed)
        pass(16_000)
        assertEquals(listOf(1), closed)
    }

    @Test
    fun muteStopsTheVoiceAndTheAnswerStillShows() = phoneTest {
        connect()
        val item = ask(1)
        send(ToPhone.Mute(1u))
        answer(item)
        assertEquals(1, answers.size)
        assertEquals(emptyList(), speaking)
        assertEquals(0L, speaker.total)
    }

    @Test
    fun muteAheadOfTheTranscriptionStillMutes() = phoneTest {
        connect()
        send(ToPhone.Start(1u))
        phone.audio(link, 1, ByteArray(6400) { 1 })
        run()
        server.hear("i1", "Why?")
        send(ToPhone.Send(1u))
        send(ToPhone.Mute(1u))
        pass(2_000)
        answer("i1")
        assertEquals(0L, speaker.total)
        assertEquals(1, answers.size)
    }

    @Test
    fun forgettingThePhoneShowsACodeThenTheDataAgain() = phoneTest {
        connect()
        send(ToPhone.ForgetPhone)
        val code = all<FromPhone.PairingCode>().last().code!!
        assertTrue(code in 100_000u..999_999u)
        take()
        pass(4_000)
        assertTrue(heard.none { it is FromPhone.PairingCode })
        pass(1_500)
        assertEquals(FromPhone.PairingCode(null), heard[0])
        assertEquals(FromPhone.Link(true), heard[1])
        assertTrue(heard[2] is FromPhone.Phone && heard[3] is FromPhone.Current && heard[4] is FromPhone.Conversations)
        exchange(1)
        assertEquals(1, answers.size, "the account session is kept")
    }

    @Test
    fun aPairingEndedWhileAwayEndsOnReturn() = phoneTest {
        connect()
        send(ToPhone.ForgetPhone)
        phone.lost(link)
        pass(6_000)
        take()
        connect()
        assertTrue(FromPhone.PairingCode(null) in heard)
    }

    @Test
    fun nothingUnderstoodFailsTheTurn() = phoneTest {
        connect()
        ask(1, text = null)
        pass(2_000)
        assertEquals(listOf(1 to Failure.NotUnderstood), failures)
    }

    @Test
    fun noNetworkRefusedCallAndExpiredSessionFailTheTurn() = phoneTest {
        connect()
        for ((turn, error, failure) in listOf(
            Triple(1, BridgeFailed() as Exception, Failure.NoNetwork),
            Triple(2, BridgeFailed(refusal = relay.call.Refusal.DISABLED), Failure.VoiceUnavailable),
            Triple(3, SessionExpired(), Failure.SessionExpired),
        )) {
            openFailure = error
            take()
            ask(turn, text = null)
            pass(10_000)
            assertEquals(listOf(turn to failure), failures)
        }
    }

    @Test
    fun aCallLostAfterTheQuestionIsReportedAndClosed() = phoneTest {
        connect()
        ask(1)
        bridges.single().lose(BridgeFailed(1006))
        pass(100)
        assertEquals(listOf(1 to Failure.NoNetwork), failures)
        assertEquals(listOf(1), closed)
    }

    @Test
    fun aFailedChatModelFailsTheTurn() = phoneTest {
        connect()
        fake.failing += "/api/chat/completions"
        delegate_(ask(1))
        // The chat is read back first: the request may have arrived.
        pass(5_000)
        assertEquals(listOf(1 to Failure.ModelFailed), failures)
    }

    private fun Rig.delegate_(item: String) {
        server.created("d", "input_item_id" to item)
        server.delegate("d", "call", "x")
        server.done("d")
        pass(3_000)
    }

    @Test
    fun aChatBusyWithAnotherPageFailsTheTurn() {
        fake.seed("chat1", busy = true)
        phoneTest {
            connect()
            send(ToPhone.Select("chat1"))
            delegate_(ask(1))
            assertEquals(listOf(1 to Failure.ModelFailed), failures)
            assertEquals(0, fake.cancels)
        }
    }

    @Test
    fun aFailedReadKeepsTheListsAndClosesNothing() {
        listed.chats = """[{"id":"a","title":"Sky","updated_at":1}]"""
        phoneTest {
            connect()
            pass(100)
            listed.broken = true
            fake.failing += "/api/v1/chats/chat1"
            take()
            send(ToPhone.AskMessages)
            send(ToPhone.Select("a"))
            pass(100)
            assertTrue(all<FromPhone.Conversations>().all { it.items.size == 1 })
            assertEquals(emptyList(), failures)
        }
    }

    @Test
    fun anOpenCallNearItsEndIsReopenedInAPauseWithoutTellingTheBadge() = phoneTest {
        connect()
        val item = ask(1)
        val end = clock.instant().plusSeconds(170)
        ends = { end }
        pass(1_000)
        assertTrue(!bridges.single().closed, "not while a question is in progress")
        answer(item)
        speaker.finish()
        pass(1_000)
        assertTrue(bridges.single().closed)
        assertEquals(emptyList(), closed)
        ends = { null }
        exchange(2)
        assertEquals(2, bridges.size)
    }

    @Test
    fun theRenewalWaitsForTheVoiceOfADelegatedAnswer() = phoneTest {
        connect()
        val item = ask(1)
        val answer = delegate(item)
        val end = clock.instant().plusSeconds(170)
        ends = { end }
        fake.finish(answer, "Done.")
        pass(3_000)
        assertEquals(listOf(1 to "Done."), answers)
        assertTrue(!bridges.single().closed, "the voice has not said the answer yet")
        server.created("r", "call_id" to "call-$item")
        server.speak("r", "Done.")
        server.done("r")
        run()
        speaker.finish()
        pass(1_000)
        assertTrue(bridges.single().closed)
    }

    @Test
    fun aTurnWhoseReportEndsWithoutOutcomeFailsWhenItIsTheLastSent() = phoneTest {
        connect()
        delegate(ask(1))
        test.backgroundScope.launch { talk.conversation.close() }
        pass(1_000)
        assertEquals(listOf(1 to Failure.ModelFailed), failures)
    }

    @Test
    fun aReplacedTurnIsNotReported() = phoneTest {
        connect()
        delegate(ask(1))
        val answer = delegate(ask(2))
        pass(3_000)
        fake.finish(answer, "Done.")
        pass(3_000)
        assertEquals(listOf(2 to "Done."), answers)
        assertEquals(emptyList(), failures)
    }

    @Test
    fun aReturnWithoutPairingSaysThereIsNone() = phoneTest {
        connect()
        send(ToPhone.ForgetPhone)
        phone.lost(link)
        pass(6_000)
        connect()
        take()
        connect("s2")
        assertTrue(FromPhone.PairingCode(null) in heard)
    }

    @Test
    fun whatComesThroughAnOlderLinkIsIgnored() = phoneTest {
        connect()
        val old = link
        connect()
        phone.lost(old)
        phone.receive(old, ToPhone.Start(1u))
        run()
        assertTrue(bridges.isEmpty())
        send(ToPhone.Start(1u))
        val sent = { sent("input_audio_buffer.append").size }
        val before = sent()
        phone.audio(old, 1, ByteArray(6400) { 1 })
        run()
        assertEquals(before, sent())
        phone.audio(link, 1, ByteArray(6400) { 1 })
        run()
        assertTrue(sent() > before)
    }

    @Test
    fun aVoiceBlockOfAnOlderTurnIsIgnored() = phoneTest {
        connect()
        ask(1)
        send(ToPhone.Start(2u))
        pass(1_000)
        val before = sent("input_audio_buffer.append").size
        phone.audio(link, 1, ByteArray(6400) { 1 })
        run()
        assertEquals(before, sent("input_audio_buffer.append").size)
    }

    @Test
    fun anApprovalIsAnnouncedBeforeTheCallCloses() = phoneTest {
        connect()
        val answer = delegate(ask(1))
        pass(60_000)
        fake.tool(answer, "pending")
        pass(3_000)
        assertEquals(emptyList(), closed)
        assertEquals(1, sent("bridge.status").size)
    }

    @Test
    fun aWorkResumedAfterAnApprovalIsBusyAgain() = phoneTest {
        connect()
        val answer = delegate(ask(1))
        fake.tool(answer, "pending")
        pass(3_000)
        server.created("s", null)
        server.done("s")
        pass(10_000)
        fake.resume(answer)
        pass(60_000)
        assertEquals(emptyList(), closed)
    }

    @Test
    fun replayOnlySaysTheAnswerNeitherThePreambleNorAnAnnouncement() = phoneTest {
        connect()
        send(ToPhone.Output(ear = false, speaker = false))
        val item = ask(1)
        server.created("d", "input_item_id" to item)
        server.speak("d", "Let me look.", 100)
        server.delegate("d", "call", "x")
        server.done("d")
        pass(1_000)
        val answer = fake.messages().last()["id"].toString().trim('"')
        fake.tool(answer, "pending")
        pass(3_000)
        server.created("st", null)
        server.speak("st", "Please approve.", 200)
        server.done("st")
        run()
        assertTrue(all<FromPhone.Phone>().none { it.canReplay })
        fake.finish(answer, "Sunny.")
        pass(3_000)
        assertTrue(all<FromPhone.Phone>().none { it.canReplay })
        server.created("f", "call_id" to "call")
        server.speak("f", "It is sunny.", 300)
        server.done("f")
        run()
        assertTrue(all<FromPhone.Phone>().last().canReplay)
        send(ToPhone.Replay)
        assertEquals(300 * 24L, speaker.total)
    }

    @Test
    fun theReplayMemoryGoesAtTheNextStart() = phoneTest {
        connect()
        send(ToPhone.Output(ear = false, speaker = false))
        exchange(1)
        assertTrue(all<FromPhone.Phone>().last().canReplay)
        send(ToPhone.Start(2u))
        send(ToPhone.Discard(2u))
        assertTrue(!all<FromPhone.Phone>().last().canReplay)
        send(ToPhone.Replay)
        assertEquals(0L, speaker.total)
    }

    /** `send` of a take whose transcription has not come yet. */
    private fun Rig.pending(turn: Int): String {
        send(ToPhone.Start(turn.toUInt()))
        phone.audio(link, turn, ByteArray(6400) { 1 })
        run()
        server.started("p$turn")
        send(ToPhone.Send(turn.toUInt()))
        return "p$turn"
    }

    private fun Rig.transcribe(item: String, text: String) {
        server.stopped(item)
        server.transcribed(item, text)
        pass(2_000)
    }

    @Test
    fun aStartDuringTheTranscriptionOfThePreviousTurnKeepsBoth() = phoneTest {
        connect()
        val first = pending(1)
        send(ToPhone.Start(2u))
        phone.audio(link, 2, ByteArray(6400) { 1 })
        run()
        transcribe(first, "One?")
        server.hear("i2", "Two?")
        send(ToPhone.Send(2u))
        pass(2_000)
        assertEquals(listOf("One?", "Two?"), fake.messages().map { it["content"].toString().trim('"') })
        assertEquals(1, bridges.size)
    }

    @Test
    fun discardingAHeldTakeLeavesTheCallToThePreviousOne() = phoneTest {
        connect()
        val first = pending(1)
        send(ToPhone.Start(2u))
        send(ToPhone.Discard(2u))
        assertEquals(emptyList(), closed)
        transcribe(first, "One?")
        assertEquals("One?", fake.messages().single()["content"].toString().trim('"'))
        assertEquals(emptyList(), failures)
    }

    @Test
    fun aConversationChangeLetsTheSentQuestionGoToItsEndInTheOldOne() {
        fake.seed("chat9")
        phoneTest {
            connect()
            val first = pending(1)
            take()
            send(ToPhone.NewConversation)
            assertNull(all<FromPhone.Current>().last().id)
            assertTrue(all<FromPhone.Messages>().last().items.isEmpty())
            assertTrue(!bridges.single().closed)
            transcribe(first, "Old?")
            answer(first, "Old answer.")
            pass(100)
            assertEquals(listOf("Old?", "Old answer."), fake.messages("chat2").map { it["content"].toString().trim('"') })
            assertTrue(all<FromPhone.Understood>().isEmpty() && answers.isEmpty() && speaking.isEmpty())
            assertEquals(0L, speaker.total)
            assertEquals(listOf(1), closed)
        }
    }

    @Test
    fun aTakeBegunWhileTheChangeWaitsGoesToTheNewConversation() {
        fake.seed("chat9")
        phoneTest {
            connect()
            val first = pending(1)
            send(ToPhone.Select("chat9"))
            take()
            send(ToPhone.Start(2u))
            phone.audio(link, 2, ByteArray(6400) { 1 })
            run()
            transcribe(first, "Old?")
            answer(first, "Old answer.")
            pass(100)
            assertEquals(2, bridges.size)
            server.hear("n", "New?")
            send(ToPhone.Send(2u))
            pass(2_000)
            answer("n", "New answer.")
            pass(100)
            assertEquals(listOf("Earlier", "New?", "New answer."), fake.messages("chat9").map { it["content"].toString().trim('"') })
            assertEquals(listOf(2 to "New answer."), answers)
            assertEquals(emptyList(), closed)
        }
    }

    @Test
    fun discardingATakeThatWaitsForTheNewConversationKeepsTheCallOfTheOldQuestion() {
        fake.seed("chat9")
        phoneTest {
            connect()
            val first = pending(1)
            send(ToPhone.Select("chat9"))
            send(ToPhone.Start(2u))
            send(ToPhone.Discard(2u))
            assertTrue(!bridges.single().closed)
            transcribe(first, "Old?")
            assertEquals("Old?", fake.messages("chat2").single()["content"].toString().trim('"'))
        }
    }

    @Test
    fun aChangeWaitsThirtySecondsAtMost() {
        fake.seed("chat9")
        phoneTest {
            connect()
            val item = ask(1)
            send(ToPhone.Select("chat9"))
            pass(29_000)
            assertTrue(!bridges.single().closed, item)
            pass(2_000)
            assertTrue(bridges.single().closed)
        }
    }

    @Test
    fun aSelectDuringADelegatedWorkKeepsItsAnswerInItsConversation() {
        fake.seed("chat9")
        phoneTest {
            connect()
            val answer = delegate(ask(1), "chat2")
            send(ToPhone.Select("chat9"))
            assertEquals(listOf(1), closed)
            take()
            fake.finish(answer, "Done.")
            pass(3_000)
            assertEquals(emptyList(), answers)
            assertEquals("\"Done.\"", fake.message(answer)["content"].toString())
        }
    }

    @Test
    fun anUnexplainedFailureIsNotGivenTheCauseOfAnEarlierOne() = phoneTest {
        connect()
        openFailure = BridgeFailed()
        ask(1, text = null)
        pass(10_000)
        openFailure = null
        take()
        send(ToPhone.Start(2u))
        phone.audio(link, 2, ByteArray(6400) { 1 })
        run()
        server.hear("a", "Why?")
        server.hear("b", null)
        send(ToPhone.Send(2u))
        pass(2_000)
        assertEquals(listOf(2 to Failure.VoiceUnavailable), failures)
    }

    @Test
    fun theEndOfAnOlderCallDoesNotCloseTheNewOne() = phoneTest {
        connect()
        exchange(1)
        take()
        bridges.single().lose(BridgeFailed(1006))
        phone.receive(link, ToPhone.Start(2u))
        run()
        assertTrue(closed.all { it != 2 }, "$closed")
    }

    @Test
    fun aSendWithoutItsStartIsNotUnderstood() = phoneTest {
        connect()
        send(ToPhone.Send(4u))
        send(ToPhone.Send(4u))
        assertEquals(listOf(4 to Failure.NotUnderstood), failures)
    }

    @Test
    fun earphonesPluggedDuringADiscreetVoiceStaySilentUntilTheNextResponse() = phoneTest {
        connect()
        send(ToPhone.Output(ear = false, speaker = false))
        val item = ask(1)
        server.created("r", "input_item_id" to item)
        server.speak("r", "a", 100)
        run()
        send(ToPhone.Output(ear = true, speaker = false))
        server.speak("r", "b", 100)
        server.done("r")
        run()
        assertEquals(0L, speaker.total)
        exchange(2)
        assertEquals(2_400L, speaker.total)
    }

    @Test
    fun theListsAreReadAgainAfterAPairingAndWhenTheDayChanges() {
        listed.chats = """[{"id":"a","title":"Sky","updated_at":${START / 1000}}]"""
        phoneTest {
            connect()
            pass(100)
            listed.chats = """[{"id":"b","title":"Sea","updated_at":${START / 1000}}]"""
            send(ToPhone.ForgetPhone)
            pass(6_000)
            assertEquals("b", all<FromPhone.Conversations>().last().items.single().id)
            pass(12 * 3_600_000L)
            assertEquals("Hier", all<FromPhone.Conversations>().last().items.single().`when`)
        }
    }

    @Test
    fun anErrorOfASideReadFailsNothing() = phoneTest {
        connect()
        exchange(1)
        ends = { error("broken") }
        take()
        pass(2_000)
        assertEquals(emptyList(), failures)
        pass(30_000)
        assertEquals(listOf(1), closed)
    }

    @Test
    fun anErrorFailsTheTurnOfTheFaultyActionAndClosesTheCall() = phoneTest {
        connect()
        send(ToPhone.Output(ear = false, speaker = false))
        exchange(1)
        speaker.broken = true
        send(ToPhone.Replay)
        assertEquals(listOf(1 to Failure.VoiceUnavailable), failures)
        assertEquals(listOf(1), closed)
        assertTrue(bridges.single().closed)
    }

    @Test
    fun aTurnWithoutAnyNewsForThreeMinutesFails() = phoneTest {
        connect()
        ask(1)
        pass(170_000)
        assertEquals(emptyList(), failures)
        pass(15_000)
        assertEquals(listOf(1 to Failure.VoiceUnavailable), failures)
    }

    @Test
    fun aConversationThatNoLongerAnswersFailsTheTurn() = phoneTest {
        connect()
        send(ToPhone.Start(1u))
        phone.audio(link, 1, ByteArray(6400) { 1 })
        run()
        server.hear("i1", "Why?")
        conversationJob.cancel()
        send(ToPhone.Send(1u))
        pass(10_000)
        assertEquals(listOf(1 to Failure.VoiceUnavailable), failures)
    }

    @Test
    fun durationsDoNotFollowTheWallClock() = phoneTest {
        connect()
        jump = 3_600_000
        exchange(1)
        jump = 7_200_000
        pass(1_000)
        assertEquals(emptyList(), closed)
    }

    @Test
    fun theMarkdownThatTheBadgeShowsBadlyIsRemoved() {
        assertEquals(
            "call __init__ and a__b__c, see wiki now",
            plain("call `__init__` and a__b__c, see [wiki](https://example.invalid/A_(b)) __now__"),
        )
    }

    @Test
    fun aCutNeverSplitsACharacter() {
        assertEquals("abc" to true, shorten("abce\u0301f", 4))
        assertEquals("ab" to true, shorten("ab\uD83D\uDE00cd", 2))
    }

    @Test
    fun titlesAndDatesFitTheBadge() {
        val day = 86_400L
        val ages = listOf(0, 1, 2, 6, 7, 13, 14, 21, 0, 0, 30)
        listed.chats = ages.mapIndexed { i, age ->
            """{"id":"$i","title":"${"long ".repeat(12)}","updated_at":${START / 1000 - age * day - i}}"""
        }.joinToString(",", "[", "]")
        phoneTest {
            connect()
            pass(100)
            val items = all<FromPhone.Conversations>().last().items
            assertEquals(10, items.size)
            assertEquals(
                listOf("Aujourd'hui", "Aujourd'hui", "Aujourd'hui", "Hier", "Il y a 2 jours", "Il y a 6 jours",
                    "La semaine dernière", "La semaine dernière", "Il y a 2 semaines", "Il y a 3 semaines"),
                items.map { it.`when` },
            )
            assertTrue(items.all { it.title.length <= 40 && it.title.endsWith("long") })
        }
    }

    @Test
    fun a_dictated_answer_reaches_the_request() = phoneTest {
        connect()
        blocked()
        dictate(1)
        assertEquals(listOf(Outcome.Sent), results)
        assertEquals(1, fake.resolved.size)
        assertTrue(all<FromPhone.Understood>().isEmpty() && all<FromPhone.Answer>().isEmpty())
        assertTrue(all<FromPhone.Current>().all { it.id == null })
        assertTrue("POST /api/v1/chats/new" !in fake.requests)
        assertTrue(sent("bridge.respond").isEmpty())
    }

    @Test
    fun an_intermediate_question_has_no_result() = phoneTest {
        connect()
        blocked(listOf("Train"), listOf("Today"))
        dictate(1)
        assertEquals(emptyList(), results)
        assertEquals(2, all<FromPhone.Alert>().size)
        assertEquals(listOf(1), closed)
        dictate(2, "Today", question = 1)
        assertEquals(listOf(Outcome.Sent), results)
    }

    @Test
    fun a_dictated_take_leaves_no_trace_in_the_call() = phoneTest {
        connect()
        exchange(1)
        blocked()
        dictate(2, "Train secret")
        assertEquals(listOf(2), closed)
        assertTrue(bridges.single().closed)
        ask(3)
        assertEquals(2, bridges.size)
        assertTrue(server.received.none { "Train secret" in it.toString() })
    }

    @Test
    fun the_call_of_a_dictated_take_closes_once_the_other_turn_is_over() = phoneTest {
        connect()
        val item = ask(1)
        val answer = delegate(item)
        blocked()
        dictate(2)
        assertEquals(listOf(Outcome.Sent), results)
        assertEquals(emptyList(), closed)
        fake.finish(answer, "Done.")
        pass(3_000)
        server.created("r", "call_id" to "call-$item")
        server.speak("r", "Done.")
        server.done("r")
        run()
        speaker.finish()
        pass(1_000)
        assertEquals(listOf(1 to "Done."), answers)
        assertEquals(listOf(2), closed)
        assertTrue(bridges.single().closed)
    }

    @Test
    fun a_work_in_a_conversation_left_does_not_keep_the_call_of_a_dictated_take() = phoneTest {
        connect()
        delegate(ask(1))
        send(ToPhone.NewConversation)
        pass(1_000)
        blocked()
        dictate(2, "Train secret")
        assertTrue(bridges.last().closed)
        val calls = bridges.size
        ask(3)
        assertEquals(calls + 1, bridges.size)
        assertTrue(server.received.none { "Train secret" in it.toString() })
    }

    @Test
    fun a_dictated_take_dropped_by_a_late_switch_says_it_failed() = phoneTest {
        connect()
        blocked()
        send(ToPhone.Dictate(1u, "a1", 0))
        phone.audio(link, 1, ByteArray(6400) { 1 })
        run()
        send(ToPhone.Send(1u))
        send(ToPhone.NewConversation)
        slept += 31_000
        pass(500)
        assertEquals(listOf(Outcome.Failed), results)
        assertTrue(failures.isEmpty())
    }

    @Test
    fun a_dictated_take_without_news_says_it_failed() = phoneTest {
        connect()
        blocked()
        send(ToPhone.Dictate(1u, "a1", 0))
        phone.audio(link, 1, ByteArray(6400) { 1 })
        run()
        send(ToPhone.Send(1u))
        slept += 181_000
        pass(500)
        assertEquals(listOf(Outcome.Failed), results)
        assertTrue(failures.isEmpty())
    }

    @Test
    fun a_dictated_take_not_understood() = phoneTest {
        connect()
        blocked()
        dictate(1, text = null)
        assertEquals(listOf(Outcome.NotUnderstood), results)
        assertTrue(failures.isEmpty())
    }

    @Test
    fun a_dictated_take_that_fails_says_why() = phoneTest {
        connect()
        blocked()
        authFailure = SessionExpired()
        dictate(1, text = null)
        pass(30_000)
        authFailure = relay.account.ServerUnreachable()
        dictate(2, text = null)
        pass(30_000)
        authFailure = BridgeFailed(refusal = relay.call.Refusal.DISABLED)
        dictate(3, text = null)
        pass(30_000)
        assertEquals(listOf(Outcome.SessionExpired, Outcome.NoNetwork, Outcome.Failed), results)
        assertTrue(failures.isEmpty())
    }

    @Test
    fun discarding_a_dictated_take_answers_nothing() = phoneTest {
        connect()
        blocked()
        send(ToPhone.Dictate(1u, "a1", 0))
        phone.audio(link, 1, ByteArray(6400) { 1 })
        run()
        server.hear("i1", "Train")
        send(ToPhone.Discard(1u))
        pass(5_000)
        assertEquals(emptyList(), results)
        assertTrue(fake.resolved.isEmpty())
    }

    @Test
    fun waking_leaves_an_old_conversation() = phoneTest {
        connect()
        exchange(1)
        take()
        listed.chats = """[{"id":"a","title":"Sea","updated_at":${START / 1000}}]"""
        slept += 11 * 60_000
        send(ToPhone.Awake(true))
        pass(100)
        assertTrue(FromPhone.Current(null, "Nouvelle conversation") in heard)
        assertEquals("Sea", all<FromPhone.Conversations>().last().items.single().title)
    }

    @Test
    fun a_take_after_a_long_sleep_starts_a_new_conversation() = phoneTest {
        connect()
        exchange(1)
        take()
        slept += 11 * 60_000
        ask(2)
        assertTrue(FromPhone.Current(null, "Nouvelle conversation") in heard)
        assertEquals(2, fake.titles().size)
    }

    @Test
    fun alerts_go_through_a_new_link() = phoneTest {
        connect()
        phone.lost(link)
        run()
        blocked()
        assertTrue(all<FromPhone.Alert>().isEmpty())
        connect()
        assertEquals("a1", all<FromPhone.Alert>().single().id)
        assertEquals(listOf(Cue.ALERT), cues)
    }

    @Test
    fun an_alert_waits_for_the_microphone() = phoneTest {
        connect()
        send(ToPhone.Start(1u))
        blocked()
        assertEquals(listOf(Cue.OPEN), cues)
        send(ToPhone.Discard(1u))
        pass(1_000)
        pass(1_000)
        assertEquals(listOf(Cue.OPEN, Cue.CANCELLED, Cue.ALERT), cues)
    }

    @Test
    fun an_alert_waits_for_the_end_of_the_voice() = phoneTest {
        connect()
        answer(ask(1))
        blocked()
        assertTrue(Cue.ALERT !in cues)
        speaker.finish()
        pass(1_000)
        assertEquals(1, cues.count { it == Cue.ALERT })
    }

    @Test
    fun work_left_in_another_conversation_does_not_hold_an_alert() = phoneTest {
        connect()
        delegate(ask(1))
        send(ToPhone.NewConversation)
        pass(1_000)
        blocked()
        pass(1_000)
        assertEquals(1, cues.count { it == Cue.ALERT })
    }

    @Test
    fun a_held_alert_that_no_longer_waits_is_not_heard() = phoneTest {
        connect()
        send(ToPhone.Start(1u))
        blocked()
        fake.block("c1")
        events.tryEmit(LiveEvent.Changed("c1", null, Change.OUTPUT))
        pass(1_000)
        send(ToPhone.Discard(1u))
        pass(1_000)
        assertTrue(Cue.ALERT !in cues)
    }

    @Test
    fun a_held_alert_is_dropped_with_the_link() = phoneTest {
        connect()
        send(ToPhone.Start(1u))
        blocked()
        phone.lost(link)
        pass(15_000)
        assertTrue(Cue.ALERT !in cues)
    }

    @Test
    fun an_alert_is_heard_and_an_answer_to_it_goes_through() = phoneTest {
        connect()
        blocked()
        assertEquals(listOf(Cue.ALERT), cues)
        send(ToPhone.Choose("a1", 0, 1))
        pass(1_000)
        assertEquals(listOf(Outcome.Sent), results)
    }

    @Test
    fun the_badge_talks_with_a_chat_until_shortly_after_its_answer() = phoneTest {
        connect()
        val item = ask(1)
        val answer = delegate(item)
        assertTrue(phone.talking("chat1"))
        fake.finish(answer, "Done.")
        pass(3_000)
        server.created("r", "call_id" to "call-$item")
        server.speak("r", "Done.")
        server.done("r")
        run()
        speaker.finish()
        pass(1_000)
        assertTrue(phone.talking("chat1"))
        slept += 16_000
        assertTrue(!phone.talking("chat1"))
    }

    @Test
    fun a_failed_or_discarded_exchange_is_over_at_once() {
        fake.failing += "/api/chat/completions"
        phoneTest {
            connect()
            delegate_(ask(1))
            pass(5_000)
            assertTrue(!phone.talking("chat1"))
            send(ToPhone.Start(2u))
            assertTrue(phone.talking("chat1"))
            send(ToPhone.Discard(2u))
            assertTrue(!phone.talking("chat1"))
        }
    }

    private fun Rig.delegatedExchange(): String {
        listed.chats = """[{"id":"chat1","title":"Sky","updated_at":${START / 1000 + 100}}]"""
        connect()
        return delegate(ask(1))
    }

    private fun Rig.answerEnds(answer: String) {
        fake.finish(answer, "Done.")
        events.tryEmit(LiveEvent.Changed("chat1", answer, Change.FINISHED))
        pass(3_000)
    }

    @Test
    fun a_delegated_answer_given_to_the_badge_is_not_alerted() = phoneTest {
        val answer = delegatedExchange()
        answerEnds(answer)
        server.created("r", "call_id" to "call-i1")
        server.speak("r", "Done.")
        server.done("r")
        run()
        speaker.finish()
        pass(12_000)
        assertEquals(listOf(1 to "Done."), answers)
        assertTrue(all<FromPhone.Alert>().isEmpty())
    }

    @Test
    fun an_answer_that_came_after_the_link_was_lost_is_alerted() = phoneTest {
        val answer = delegatedExchange()
        phone.lost(link)
        run()
        answerEnds(answer)
        pass(12_000)
        connect()
        pass(2_000)
        assertEquals(1, all<FromPhone.Alert>().size)
    }

    @Test
    fun a_trial_link_gets_no_alert() = phoneTest {
        connect()
        phone.lost(link)
        run()
        blocked()
        link = phone.connected("s2", true)
        run()
        assertTrue(all<FromPhone.Alert>().isEmpty())
    }

    @Test
    fun an_exchange_counts_while_the_badge_hears_it_in_its_conversation() {
        listed.chats = """[{"id":"chat1","title":"Sky","updated_at":${START / 1000}}]"""
        phoneTest {
            connect()
            delegate(ask(1))
            phone.lost(link)
            run()
            assertTrue(!phone.talking("chat1"))
            connect()
            send(ToPhone.NewConversation)
            pass(1_000)
            assertTrue(!phone.talking("chat1"))
        }
    }

    @Test
    fun an_answer_still_being_said_counts_until_shortly_after_its_end() = phoneTest {
        connect()
        answer(ask(1), millis = 2_000)
        slept += 16_000
        assertTrue(phone.talking("chat1"))
        speaker.finish()
        run()
        assertTrue(phone.talking("chat1"))
        slept += 16_000
        assertTrue(!phone.talking("chat1"))
    }

    @Test
    fun a_dictated_take_is_not_an_exchange_of_the_conversation() = phoneTest {
        connect()
        exchange(1)
        slept += 16_000
        blocked()
        send(ToPhone.Dictate(2u, "a1", 0))
        assertTrue(!phone.talking("chat1"))
    }

    @Test
    fun a_dictated_take_keeps_the_call_of_the_take_that_follows() = phoneTest {
        connect()
        blocked()
        send(ToPhone.Dictate(1u, "a1", 0))
        phone.audio(link, 1, ByteArray(6400) { 1 })
        run()
        send(ToPhone.Send(1u))
        send(ToPhone.Start(2u))
        phone.audio(link, 2, ByteArray(6400) { 1 })
        run()
        server.hear("i1", "Train")
        pass(2_000)
        assertEquals(listOf(Outcome.Sent), results)
        assertTrue(!bridges.last().closed)
    }

    @Test
    fun a_dictated_take_keeps_the_call_of_a_work_under_way() = phoneTest {
        connect()
        delegate(ask(1))
        blocked()
        dictate(2)
        assertTrue(!bridges.last().closed)
    }

    @Test
    fun a_dictated_take_goes_on_across_a_change_of_conversation() = phoneTest {
        connect()
        blocked()
        send(ToPhone.Dictate(1u, "a1", 0))
        phone.audio(link, 1, ByteArray(6400) { 1 })
        run()
        send(ToPhone.NewConversation)
        server.hear("i1", "Train")
        run()
        send(ToPhone.Send(1u))
        pass(2_000)
        assertEquals(listOf(Outcome.Sent), results)
    }

}
