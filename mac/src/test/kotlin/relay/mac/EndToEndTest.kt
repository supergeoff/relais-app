package relay.mac

import java.net.ServerSocket
import java.net.URI
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.java_websocket.client.WebSocketClient
import org.java_websocket.handshake.ServerHandshake
import relay.account.Stored
import relay.call.kind
import relay.call.value

private fun JsonObject.text(name: String) = get(name)?.jsonPrimitive?.content

/** The message as the test reads it: role, text, and what the voice said about it. */
private fun line(message: JsonObject): String {
    val voice = (message["meta"] as? JsonObject)?.get("voice") as? JsonObject
    val speech = (voice?.get("speech") as? JsonArray).orEmpty().joinToString {
        val said = it.jsonObject
        said.text("transcript") + if (said.text("interrupted") == "true") " (interrupted)" else ""
    }
    return "${message.text("role")}: ${message.text("content")}" + if (speech.isEmpty()) "" else " | $speech"
}

/** The real program, a fake Open WebUI that keeps its state, a muted output and a real local link. */
class EndToEndTest {
    private val directory = Files.createTempDirectory("relay-end")
    private val clock = TestClock()
    private val server = MockWebServer()
    private val fake = FakeServer(clock)
    private val output = CopyOnWriteArrayList<String>()
    private val stop = CompletableDeferred<Unit>()
    private val port = ServerSocket(0).use { it.localPort }
    private lateinit var running: kotlinx.coroutines.Deferred<Int>
    private val pages = mutableListOf<Page>()

    @BeforeTest
    fun start() {
        server.dispatcher = fake
        server.start()
    }

    private fun run(idle: Int = 20) {
        val store = FileStore(directory)
        val (token, expires) = fake.issue()
        store.save(Stored("http://127.0.0.1:${server.port}", "s", token, expires, "secret-refresh"))
        running = CoroutineScope(Dispatchers.Default).async {
            relay(
                Relay(port, stop, { null }, ticks = clock::ticks),
                store, OkHttpClient(), clock, Settings(null, idle),
            ) { output += it }
        }
        until("ready") { output.any { "Relais prêt" in it } }
    }

    @AfterTest
    fun end() {
        stop.complete(Unit)
        runBlocking { withTimeout(15_000) { running.await() } }
        pages.forEach { it.close() }
        server.close()
        directory.toFile().deleteRecursively()
        assertEquals(emptyList<String>(), fake.problems.toList())
        assertEquals(emptyList<String>(), fake.calls.filter { it.socket.auth != null }.flatMap { it.realtime.refused })
        val journal = output.joinToString("\n")
        // Every text of a conversation in these tests has one of these words.
        assertTrue(listOf("secret", "Sky", "Seeded", "Earlier").none { it in journal }, journal)
    }

    private fun until(what: String, condition: () -> Boolean) {
        val end = System.nanoTime() + 10_000_000_000
        while (!condition()) {
            check(System.nanoTime() < end) { "never: $what\n$output\n${fake.problems}" }
            Thread.sleep(10)
        }
    }

    private inner class Page(private val session: String) : WebSocketClient(
        URI("ws://127.0.0.1:$port/badge"), mapOf("Origin" to PAGE_ORIGIN),
    ) {
        private val queue = LinkedBlockingQueue<JsonObject>()
        val seen = CopyOnWriteArrayList<JsonObject>()
        @Volatile var closeCode = 0
        override fun onOpen(handshake: ServerHandshake) {}
        override fun onMessage(message: String) {
            val json = Json.parseToJsonElement(message).jsonObject
            seen += json
            queue += json
        }
        override fun onClose(code: Int, reason: String, remote: Boolean) {
            closeCode = code
        }
        override fun onError(error: Exception) {}

        fun link(): Page {
            pages += this
            assertTrue(connectBlocking(5, TimeUnit.SECONDS))
            send("""{"type":"hello","version":1,"session":"$session"}""")
            next("messages")
            send("""{"type":"output","ear":true,"speaker":false}""")
            return this
        }

        fun next(type: String, turn: Int? = null, such: (JsonObject) -> Boolean = { true }): JsonObject {
            while (true) {
                val next = queue.poll(10, TimeUnit.SECONDS) ?: error("no $type $turn\n$output\n${fake.problems}\n$seen")
                if (next.kind() == type && (turn == null || next.value("turn") == "$turn") && such(next)) return next
            }
        }

        fun got(type: String, turn: Int) = seen.any { it.kind() == type && it.text("turn") == "$turn" }

        /** Blocks of 100 ms at 16 kHz, loud or silent. */
        fun voice(turn: Int, blocks: Int, loud: Boolean = true) = repeat(blocks) {
            val frame = ByteBuffer.allocate(4 + 3200).order(ByteOrder.LITTLE_ENDIAN).putInt(turn)
            if (loud) repeat(1600) { frame.putShort(8000) }
            send(frame.array())
        }

        /** Waits for the end of the voice of [turn]: a take that follows before would cut it. */
        fun heard(turn: Int) = until("the voice of $turn is heard") {
            seen.any { it.kind() == "speaking" && it.text("turn") == "$turn" && it.text("on") == "false" }
        }

        fun start(turn: Int) = send("""{"type":"start","turn":$turn}""")
        fun sendTake(turn: Int) = send("""{"type":"send","turn":$turn}""")

        /** A whole question, with what the voice will hear and how it will answer. */
        fun ask(turn: Int, question: String, plan: Plan) {
            fake.transcripts += question
            fake.plans += plan
            start(turn)
            voice(turn, 5)
            sendTake(turn)
        }
    }

    private fun page(session: String = "one") = Page(session).link()

    private fun conversation(chat: String = "chat1") = fake.web.messages(chat).map(::line)

    /** The messages in the order of the branch, each one the child of the one before. */
    private fun assertChain(chat: String = "chat1") {
        val messages = fake.web.messages(chat)
        messages.zipWithNext().forEach { (before, after) -> assertEquals(before.text("id"), after.text("parentId")) }
    }

    /** The message of the chat model, once the relay asked for it. */
    private fun pendingAnswer(chat: String = "chat1"): String {
        var id: String? = null
        until("a request to the model in $chat") {
            id = runCatching { fake.web.messages(chat).lastOrNull { it.text("done") == "false" }?.text("id") }.getOrNull()
            id != null
        }
        return id!!
    }

    private fun commands(kind: String) = fake.calls.filter { it.socket.auth != null }
        .flatMap { it.realtime.received.toList() }.filter { it.kind() == kind }

    @Test
    fun aQuestionAnsweredByTheVoiceThenOneGivenToTheModelWithATool() {
        run()
        val page = page()
        page.ask(1, "secret first question", Plan("secret first answer"))
        assertEquals("secret first question", page.next("understood", 1).value("text"))
        assertEquals("secret first answer", page.next("answer", 1).value("text"))
        until("the reply is written") { conversation().size == 2 }
        page.heard(1)
        page.ask(2, "secret weather", Plan("secret looking", request = "secret reworded", after = "secret it is sunny"))
        val id = pendingAnswer()
        assertEquals(listOf("secret weather"), fake.web.asked)
        fake.web.answer(
            id,
            "secret sunny",
            """[{"type":"function_call","call_id":"t","name":"weather","status":"completed"},
            {"type":"function_call_output","call_id":"t","output":[]},
            {"type":"message","status":"completed","content":[{"type":"output_text","text":"secret sunny"}]}]""",
        )
        assertEquals("secret sunny", page.next("answer", 2).value("text"))
        until("what the voice said is saved") { "secret it is sunny" in conversation().last() }
        assertEquals(
            listOf(
                "user: secret first question",
                "assistant: secret first answer | secret first answer",
                "user: secret weather",
                "assistant: secret sunny | secret looking, secret it is sunny",
            ),
            conversation(),
        )
        assertChain()
        assertEquals("completed", commands("bridge.result").single().value("status"))
        assertEquals(1, fake.calls.size)
    }

    @Test
    fun aQuestionWithAPauseInTheMiddleIsOneMessageAndOneRequest() {
        run()
        val page = page()
        fake.transcripts += listOf("secret before the pause", "secret after it")
        fake.plans += Plan("secret answer")
        page.start(1)
        page.voice(1, 3)
        page.voice(1, 12, loud = false)
        page.voice(1, 3)
        page.sendTake(1)
        val whole = "secret before the pause secret after it"
        assertEquals(whole, page.next("understood", 1).value("text"))
        until("the signals are followed") { fake.followed.get() > 0 }
        page.next("answer", 1)
        until("the reply is written") { conversation().size == 2 }
        assertEquals("user: $whole", conversation().first())
        assertEquals(1, commands("bridge.respond").size)
    }

    @Test
    fun bootDuringTheListeningWritesNothingAndTheNextQuestionIsAnswered() {
        run()
        val page = page()
        fake.transcripts += "secret thrown away"
        page.start(1)
        page.voice(1, 3)
        page.voice(1, 8, loud = false)
        until("the first words are heard") { fake.calls.isNotEmpty() && fake.transcripts.isEmpty() }
        page.send("""{"type":"discard","turn":1}""")
        page.next("call_closed", 1)
        until("the call is closed") { fake.calls.single().closed }
        assertEquals(emptyMap<String, String>(), fake.web.titles())
        page.ask(2, "secret kept", Plan("secret answer"))
        page.next("answer", 2)
        until("the reply is written") { conversation().size == 2 }
        assertEquals("user: secret kept", conversation().first())
        assertEquals(1, fake.web.titles().size)
        assertEquals(2, fake.calls.size)
        assertTrue(!page.got("understood", 1) && !page.got("answer", 1))
    }

    @Test
    fun pwrDuringTheVoiceTruncatesItAndMarksTheMessageInterrupted() {
        run()
        val page = page()
        page.ask(1, "secret long question", Plan("secret long answer", millis = 5_000))
        page.next("speaking", 1) { it.value("on") == "true" }
        until("the reply is written") { conversation().size == 2 }
        Thread.sleep(400)
        page.send("""{"type":"mute","turn":1}""")
        page.ask(2, "secret next", Plan("secret next answer"))
        page.next("answer", 2)
        val cut = commands("conversation.item.truncate").single()
        assertTrue(cut.value("audio_end_ms").toInt() in 200..3_000, "$cut")
        until("all is written") { conversation().size == 4 && "(interrupted)" in conversation()[1] }
        assertEquals("assistant: secret long answer | secret long answer (interrupted)", conversation()[1])
        assertEquals("assistant: secret next answer | secret next answer", conversation()[3])
        assertChain()
    }

    @Test
    fun anotherConversationIsChosenDuringAWorkAndAskedThere() {
        fake.web.seed("other")
        run()
        val page = page()
        page.ask(1, "secret slow question", Plan("secret looking", request = "secret slow"))
        val id = pendingAnswer("chat2")
        page.heard(1)
        page.send("""{"type":"select","id":"other"}""")
        page.next("current") { it.text("id") == "other" }
        page.ask(2, "secret elsewhere", Plan("secret here"))
        assertEquals("secret here", page.next("answer", 2).value("text"))
        fake.web.finish(id, "secret late")
        until("both are written") {
            conversation("other").size == 3 && "secret late" in conversation("chat2").last()
        }
        assertEquals(
            listOf("user: Earlier", "user: secret elsewhere", "assistant: secret here | secret here"),
            conversation("other"),
        )
        assertEquals(
            listOf("user: secret slow question", "assistant: secret late | secret looking"),
            conversation("chat2"),
        )
        assertChain("chat2")
        assertTrue(!page.got("answer", 1) && !page.got("failed", 1))
    }

    @Test
    fun aLinkCutFor5SecondsKeepsTheCallAndOneOf15SecondsClosesIt() {
        run()
        var page = page()
        page.ask(1, "secret one", Plan("secret answer one"))
        page.next("answer", 1)
        page.closeBlocking()
        Thread.sleep(100)
        clock.advance(5)
        Thread.sleep(700)
        page = page()
        page.ask(2, "secret two", Plan("secret answer two"))
        page.next("answer", 2)
        assertEquals(1, fake.calls.size)
        page.closeBlocking()
        Thread.sleep(100)
        clock.advance(15)
        until("the call is closed") { fake.calls.single().closed }
        page = page()
        page.ask(3, "secret three", Plan("secret answer three"))
        page.next("answer", 3)
        assertEquals(2, fake.calls.size)
        until("all is written") { conversation().size == 6 }
        assertChain()
    }

    @Test
    fun aCallOf14MinutesIsRenewedInAPauseAndOpenedAgainWithANewToken() {
        run(idle = 3_600)
        val page = page()
        page.ask(1, "secret early", Plan("secret answer one"))
        page.next("answer", 1)
        val first = fake.calls.single()
        fun pings() = first.realtime.received.toList().count { it.kind() == "bridge.ping" }
        // 14 minutes, in steps under the 45 s after which a silent server is lost.
        var minutes = 0
        repeat(28) {
            val before = pings()
            clock.advance(30)
            // Two reads: the second one is of a tick that began after the advance.
            val read = clock.reads.get()
            until("a tick of the phone") { clock.reads.get() >= read + 2 }
            until("a ping or the renewal") { pings() > before || first.closed }
            if (!first.closed) minutes = (it + 1) / 2
        }
        assertTrue(first.closed, "still open after $minutes min")
        assertTrue(minutes in 11..12, "closed after $minutes min")
        page.ask(2, "secret late", Plan("secret answer two"))
        page.next("answer", 2)
        assertEquals(2, fake.calls.size)
        assertTrue(fake.calls[1].socket.auth!!.value("token") != first.socket.auth!!.value("token"))
        assertEquals(2, fake.tokens.size)
        assertTrue(page.seen.none { it.kind() == "call_closed" || it.kind() == "failed" })
        until("all is written") { conversation().size == 4 }
    }

    @Test
    fun anApprovalGivenElsewhereIsFollowedByTheAnswer() {
        run()
        val page = page()
        page.ask(1, "secret delete it", Plan("secret asking", request = "secret delete", after = "secret done now"))
        val id = pendingAnswer()
        fake.web.tool(id, "pending")
        page.next("approval", 1)
        until("the approval is announced") { commands("bridge.status").any { it.value("status") == "approval" } }
        fake.web.resume(id)
        Thread.sleep(800)
        fake.web.finish(id, "secret deleted")
        assertEquals("secret deleted", page.next("answer", 1).value("text"))
        until("what the voice said is saved") { "secret done now" in conversation().last() }
        assertEquals(
            listOf(
                "user: secret delete it",
                "assistant: secret deleted | secret asking, secret announcement, secret done now",
            ),
            conversation(),
        )
    }

    @Test
    fun aPageReplacedDuringAnAnswerIsClosedAndTheNewOneHearsNothingOfIt() {
        run()
        val old = page()
        old.ask(1, "secret old question", Plan("secret old answer", millis = 5_000))
        old.next("speaking", 1) { it.value("on") == "true" }
        val new = page("two")
        until("the old page is closed") { old.closeCode == 4002 }
        until("the call of the old page is closed") { fake.calls.single().closed }
        new.ask(1, "secret new question", Plan("secret new answer"))
        assertEquals("secret new answer", new.next("answer", 1).value("text"))
        assertTrue(new.seen.none { it.kind() == "answer" && it.text("text") == "secret old answer" })
        until("all is written") { conversation().size == 4 }
        assertEquals("user: secret old question", conversation()[0])
        assertTrue("secret old answer" in conversation()[1], "${conversation()}")
        assertChain()
    }
}
