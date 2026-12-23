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
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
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
import relay.link.ToPhone
import relay.webui.FakeWebUi
import relay.webui.WebUi

/** 2026-12-23 12:00 UTC: the virtual time starts there. */
private const val START = 1_798_027_200_000L

private class Sounds : Speaker {
    var queued = 0L
    var played = 0L
    var total = 0L
    var stops = 0
    override val idle = MutableSharedFlow<Unit>(extraBufferCapacity = 100)

    override fun play(pcm24k: ByteArray) {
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

class PhoneTest {
    private val server = MockWebServer()
    private val fake = FakeWebUi()
    private val listed = Listed(fake)

    @BeforeTest
    fun start() {
        server.dispatcher = listed
        server.start()
    }

    @AfterTest
    fun stop() = server.close()

    private inner class Rig(val test: TestScope) {
        val bridges = mutableListOf<FakeBridge>()
        val speaker = Sounds()
        var openFailure: Exception? = null
        var authFailure: Exception? = null
        var ends: () -> Instant? = { null }
        val heard = mutableListOf<FromPhone>()
        lateinit var talk: Talk
        private var ids = 0
        private var items = 0
        val clock = object : Clock() {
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
                    clock,
                    { FakeBridge(openFailure).also { bridges += it } },
                    { authFailure?.let { throw it }; Auth("https://example.invalid", "token", "m") },
                    { conversation.context() },
                )
                conversation = Conversation(test.backgroundScope, call, web, out, { "m" }, { "c${++ids}" }, onCall = onCall)
                Talk(call, conversation).also { talk = it }
            },
            web,
            speaker,
            clock,
            ZoneOffset.UTC,
            "Pixel",
            accessEnds = { ends() },
        )

        init {
            test.backgroundScope.launch { phone.messages.collect { heard += it } }
        }

        val server get() = bridges.last().server
        fun run() = test.runCurrent()
        fun pass(millis: Long) {
            test.advanceTimeBy(millis)
            test.runCurrent()
        }
        fun sent(type: String) = bridges.flatMap { it.server.received }.filter { it.kind() == type }

        fun connect(session: String = "s1") {
            phone.connected(session)
            run()
        }

        fun send(message: ToPhone) {
            phone.receive(message)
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
            phone.audio(turn, ByteArray(6400) { 1 })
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

        fun exchange(turn: Int, text: String = "Because.") {
            answer(ask(turn), text)
            speaker.finish()
            run()
        }

        /** The voice hands the request to the chat model. Returns the id of its message. */
        fun delegate(item: String): String {
            server.created("d-$item", "input_item_id" to item)
            server.delegate("d-$item", "call-$item", "x")
            server.done("d-$item")
            pass(1_000)
            return fake.messages().last()["id"].toString().trim('"')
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
        phone.audio(1, ByteArray(6400) { 1 })
        run()
        server.hear("i1", "Why?")
        send(ToPhone.Send(1u))
        send(ToPhone.Send(1u))
        pass(2_000)
        assertEquals(1, all<FromPhone.Understood>().size)
        assertEquals(1, sent("bridge.respond").size)
    }

    @Test
    fun discardWritesNothingAndClosesTheCall() = phoneTest {
        connect()
        send(ToPhone.Start(1u))
        phone.audio(1, ByteArray(6400) { 1 })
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
        phone.audio(1, ByteArray(6400) { 1 })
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
    fun theSameSessionWithinTenSecondsResumesAndGetsTheMissedAnswer() = phoneTest {
        connect()
        val answer = delegate(ask(1))
        phone.lost()
        fake.finish(answer, "While away.")
        pass(3_000)
        take()
        connect()
        assertEquals(FromPhone.Link(true), heard.first())
        assertEquals(listOf(1 to "While away."), answers)
        assertEquals(1, bridges.size)
        assertTrue(!bridges.single().closed)
    }

    @Test
    fun aDiscardedTurnIsNeverSaidAgain() = phoneTest {
        connect()
        ask(1, "Why?")
        send(ToPhone.Start(2u))
        send(ToPhone.Discard(2u))
        phone.lost()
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
        phone.lost()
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
        phone.lost()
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
        phone.audio(1, ByteArray(6400) { 1 })
        run()
        server.hear("i1", "Why?")
        run()
        phone.lost()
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
        phone.audio(1, ByteArray(6400) { 1 })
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
        val code = all<FromPhone.PairingCode>().single().code!!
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
        phone.lost()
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
        assertEquals(listOf(1 to Failure.VoiceUnavailable), failures)
        assertEquals(listOf(1), closed)
    }

    @Test
    fun aFailedChatModelFailsTheTurn() = phoneTest {
        connect()
        fake.failing += "/api/chat/completions"
        delegate_(ask(1))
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
    fun anErrorInThePhoneFailsTheTurn() = phoneTest {
        connect()
        send(ToPhone.Start(1u))
        ends = { error("broken") }
        pass(2_000)
        assertEquals(listOf(1 to Failure.VoiceUnavailable), failures)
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
}
