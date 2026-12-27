package relay.mac

import java.net.ServerSocket
import java.net.URI
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.concurrent.CompletableFuture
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
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.java_websocket.client.WebSocketClient
import org.java_websocket.handshake.ServerHandshake
import relay.account.Stored
import relay.call.FakeSocket
import relay.call.kind
import relay.call.value

private fun reply(body: String, code: Int = 200) = MockResponse.Builder().code(code).body(body).build()

/** The whole program against a fake Open WebUI, without any sound. */
class RelayTest {
    private val directory = Files.createTempDirectory("relay-run")
    private val server = MockWebServer()
    private val output = CopyOnWriteArrayList<String>()
    private val stop = CompletableDeferred<Unit>()
    private val port = ServerSocket(0).use { it.localPort }
    private var models = """{"data":[{"id":"m"}]}"""
    private var expired = false
    private var slow = false
    private var local: Server? = null
    private var refreshRefused = false
    /** One for each call opened. */
    private val sockets = CopyOnWriteArrayList<FakeSocket>()
    private val socket get() = sockets.last()
    private var machines = "[]"
    private var features = """{}"""
    private val chats = mutableMapOf<String, String>()

    private fun answering() = FakeSocket { realtime ->
        var heard = false
        realtime.onCommand = { command ->
            when (command.kind()) {
                "input_audio_buffer.append" -> if (!heard) {
                    heard = true
                    realtime.hear("i1", "secret question")
                }
                "bridge.respond" -> {
                    realtime.created("r1", "input_item_id" to "i1")
                    realtime.speak("r1", "secret answer")
                    realtime.done("r1")
                }
            }
        }
    }

    private val messages = LinkedHashMap<String, JsonElement>()
    private var current: JsonElement = JsonNull

    private fun keep(request: RecordedRequest) {
        val history = Json.parseToJsonElement(request.body!!.utf8()).jsonObject.getValue("chat").jsonObject
            .getValue("history").jsonObject
        messages.putAll(history.getValue("messages").jsonObject)
        current = history.getValue("currentId")
    }

    @BeforeTest
    fun start() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.url.encodedPath
                return when {
                    path == "/api/v1/audio/realtime" -> answering().also(sockets::add).response()
                    path == "/api/v1/auths/sessions/refresh" -> when {
                        refreshRefused -> reply("{}", 401)
                        // An access that ends in less than the margin at which a call is renewed.
                        else -> reply("""{"session_id":"s","token":"t","expires_at":${System.currentTimeMillis() / 1000 + 100},"refresh_token":"r"}""")
                    }
                    path == "/api/v1/auths/" && slow -> MockResponse.Builder().headersDelay(30, TimeUnit.SECONDS).build()
                    path == "/api/v1/auths/" -> if (expired) reply("{}", 401) else reply("""{"name":"Ada"}""")
                    path == "/api/models" -> reply(models)
                    path == "/api/v1/users/user/settings" -> reply("""{"ui":{}}""")
                    path == "/api/config" -> reply("""{"features":$features}""")
                    path == "/api/v1/machines/" -> reply(machines)
                    path.removePrefix("/api/v1/chats/") in chats -> reply(chats.getValue(path.removePrefix("/api/v1/chats/")))
                    path == "/api/v1/chats/" -> reply("[]")
                    path == "/api/v1/chats/new" || (path == "/api/v1/chats/secret-chat" && request.method == "POST") -> {
                        keep(request)
                        reply("""{"id":"secret-chat"}""")
                    }
                    path == "/api/v1/chats/secret-chat" -> reply(
                        """{"id":"secret-chat","title":"secret title","run_ids":[],"chat":{"models":["m"],"history":{"currentId":$current,"messages":${JsonObject(messages)}}}}""",
                    )
                    else -> reply("{}", 500)
                }
            }
        }
        server.start()
        FileStore(directory).save(Stored("http://127.0.0.1:${server.port}", "s", "secret-token", 4102444800, "secret-refresh"))
    }

    @AfterTest
    fun end() {
        stop.complete(Unit)
        server.close()
        directory.toFile().deleteRecursively()
    }

    private fun run(vararg args: String) = CompletableFuture.supplyAsync {
        command(args.toList(), directory, { output += it }, Relay(port, stop, { null }, onServer = { local = it })) { false }
    }

    private fun until(what: String, condition: () -> Boolean) {
        val end = System.nanoTime() + 20_000_000_000
        while (!condition()) {
            check(System.nanoTime() < end) { "never: $what\n$output" }
            Thread.sleep(10)
        }
    }

    private fun said(text: String) = until(text) { output.any { text in it } }

    private inner class Page : WebSocketClient(
        URI("ws://127.0.0.1:$port/badge"), mapOf("Origin" to "http://127.0.0.1:8765"),
    ) {
        val received = LinkedBlockingQueue<String>()
        override fun onOpen(handshake: ServerHandshake) {}
        override fun onMessage(message: String) {
            received += message
        }
        override fun onClose(code: Int, reason: String, remote: Boolean) {}
        override fun onError(error: Exception) {}
        fun until(type: String): String {
            while (true) {
                val next = received.poll(20, TimeUnit.SECONDS) ?: error("no $type\n$output")
                if ("\"type\":\"$type\"" in next) return next
            }
        }
    }

    @Test
    fun aQuestionGoesFromThePageToAnAnswerAndTheJournalKeepsNoText() {
        val done = run()
        said("Relais prêt")
        assertTrue("http://127.0.0.1:8765" in output.joinToString())
        // The session belongs to the running relay.
        assertEquals(null, lock(directory))
        val page = Page()
        assertTrue(page.connectBlocking(5, TimeUnit.SECONDS))
        page.send("""{"type":"hello","version":1,"session":"p"}""")
        page.until("hello")
        page.until("messages")
        page.send("""{"type":"output","ear":true,"speaker":false}""")
        page.send("""{"type":"start","turn":1}""")
        page.send(ByteBuffer.allocate(3204).order(ByteOrder.LITTLE_ENDIAN).putInt(1).array())
        page.send("""{"type":"send","turn":1}""")
        assertTrue("secret question" in page.until("understood"))
        assertTrue("secret answer" in page.until("answer"))
        said("Réponse reçue")
        assertEquals("secret-token", socket.auth!!.value("token"))
        assertEquals("m", socket.auth!!.value("model_id"))
        stop.complete(Unit)
        assertEquals(0, done.get(15, TimeUnit.SECONDS))
        assertTrue(page.isClosing || page.isClosed || page.run { closeBlocking(); true })
        val journal = output.joinToString("\n")
        for (event in listOf("Page reliée", "Appel ouvert", "Question comprise", "Appel fermé après")) {
            assertTrue(event in journal, "$event\n$journal")
        }
        assertTrue("secret" !in journal && "${server.port}" !in journal, journal)
        lock(directory)!!.close()
    }

    private fun seed(id: String, models: String, machine: String? = null) {
        chats[id] = """{"id":"$id","title":"t","run_ids":[],"chat":{"models":$models,"machine_id":${machine?.let { "\"$it\"" }},"history":{"messages":{}}}}"""
    }

    private fun linked(): Page {
        val page = Page()
        assertTrue(page.connectBlocking(5, TimeUnit.SECONDS))
        page.send("""{"type":"hello","version":1,"session":"p"}""")
        page.until("messages")
        return page
    }

    /** The first message of the call that this take opens. */
    private fun Page.auth(turn: Int, chat: String? = null): String {
        val before = sockets.size
        if (chat != null) send("""{"type":"select","id":"$chat"}""")
        send("""{"type":"start","turn":$turn}""")
        until("call $turn") { sockets.size > before && sockets.last().auth != null }
        return sockets.last().auth.toString().also { send("""{"type":"discard","turn":$turn}""") }
    }

    @Test
    fun theCallIsOpenedWithTheModelAndTheMachineOfTheConversation() {
        models = """{"data":[{"id":"m"},{"id":"n"},{"id":"bare","info":{"meta":{"capabilities":{"terminal":false}}}}]}"""
        features = """{"enable_tool_servers":true}"""
        machines = """[{"id":"box"}]"""
        seed("plain", """["n"]""")
        seed("onbox", """["n"]""", "box")
        seed("gone", """["gone"]""", "box")
        seed("lost", """["n"]""", "elsewhere")
        seed("refuses", """["bare"]""", "box")
        seed("agent", """["agent:box:x:y"]""", "box")
        val done = run("relais")
        said("Relais prêt")
        val page = linked()
        fun expected(model: String, chat: String? = null, machine: String? = null) =
            """{"type":"auth","token":"secret-token","model_id":"$model"""" +
                (chat?.let { ""","chat_id":"$it"""" } ?: "") + (machine?.let { ""","machine_id":"$it"""" } ?: "") + "}"
        assertEquals(expected("m"), page.auth(1))
        assertEquals(expected("n", "plain"), page.auth(2, "plain"))
        assertEquals(expected("n", "onbox", "box"), page.auth(3, "onbox"))
        assertEquals(expected("m", "gone", "box"), page.auth(4, "gone"))
        assertEquals(expected("n", "lost"), page.auth(5, "lost"))
        assertEquals(expected("bare", "refuses"), page.auth(6, "refuses"))
        assertEquals(expected("agent:box:x:y", "agent", "box"), page.auth(7, "agent"))
        stop.complete(Unit)
        assertEquals(0, done.get(15, TimeUnit.SECONDS))
    }

    @Test
    fun aNewConversationIsCalledWithTheMachineOfItsModel() {
        models = """{"data":[{"id":"m","info":{"meta":{"machineId":"box"}}}]}"""
        features = """{"enable_tool_servers":true}"""
        machines = """[{"id":"box"}]"""
        val done = run("relais")
        said("Relais prêt")
        assertEquals("""{"type":"auth","token":"secret-token","model_id":"m","machine_id":"box"}""", linked().auth(1))
        stop.complete(Unit)
        assertEquals(0, done.get(15, TimeUnit.SECONDS))
    }

    @Test
    fun aConversationWithSeveralModelsOpensNoCall() {
        seed("two", """["m","n"]""")
        val done = run("relais")
        said("Relais prêt")
        val page = linked()
        page.send("""{"type":"select","id":"two"}""")
        page.send("""{"type":"start","turn":1}""")
        page.send("""{"type":"send","turn":1}""")
        assertTrue("model_failed" in page.until("failed"))
        assertEquals(0, sockets.size)
        stop.complete(Unit)
        assertEquals(0, done.get(15, TimeUnit.SECONDS))
    }

    /** A question heard to its answer, by earphones. */
    private fun Page.question() {
        send("""{"type":"output","ear":true,"speaker":false}""")
        send("""{"type":"start","turn":1}""")
        send(ByteBuffer.allocate(3204).order(ByteOrder.LITTLE_ENDIAN).putInt(1).array())
        send("""{"type":"send","turn":1}""")
        until("answer")
    }

    @Test
    fun theCallIsClosedAfterTheIdleTimeOfTheSettings() {
        Files.writeString(directory.resolve("reglages.json"), """{"inactivite_secondes":1}""")
        val done = run("relais")
        said("Relais prêt")
        linked().question()
        val answered = System.nanoTime()
        said("Appel fermé")
        assertTrue(System.nanoTime() - answered < 8_000_000_000)
        stop.complete(Unit)
        assertEquals(0, done.get(15, TimeUnit.SECONDS))
    }

    @Test
    fun aCallWhoseAccessEndsSoonIsClosedInTheFirstPause() {
        FileStore(directory).save(Stored("http://127.0.0.1:${server.port}", "s", "t", System.currentTimeMillis() / 1000 + 100, "r"))
        val done = run("relais")
        said("Relais prêt")
        linked().question()
        val answered = System.nanoTime()
        // Far sooner than the 20 s of the idle time.
        said("Appel fermé")
        assertTrue(System.nanoTime() - answered < 8_000_000_000)
        stop.complete(Unit)
        assertEquals(0, done.get(15, TimeUnit.SECONDS))
    }

    @Test
    fun aStopDuringTheStartDoesNotWaitForTheServer() {
        slow = true
        val done = run("relais")
        until("the first request") { server.requestCount > 0 }
        stop.complete(Unit)
        assertEquals(0, done.get(3, TimeUnit.SECONDS))
        lock(directory)!!.close()
    }

    @Test
    fun aLocalServerThatFailsStopsTheRelayWithStatusOne() {
        val done = run("relais")
        said("Relais prêt")
        local!!.failed(java.io.IOException("secret"))
        assertEquals(1, done.get(15, TimeUnit.SECONDS))
        assertTrue(output.any { "liaison locale" in it && "IOException" in it }, "$output")
        assertTrue(output.none { "secret" in it })
    }

    @Test
    fun aFailureNobodyCatchesIsWrittenByItsClassAlone() {
        val done = run("relais")
        said("Relais prêt")
        Thread { throw IllegalStateException("secret") }.apply { start() }.join()
        said("Erreur inattendue (IllegalStateException).")
        runBlocking { CoroutineScope(SupervisorJob() + classOnly { output += it }).launch { error("secret") }.join() }
        assertEquals(2, output.count { "Erreur inattendue" in it })
        assertTrue(output.none { "secret" in it })
        stop.complete(Unit)
        assertEquals(0, done.get(15, TimeUnit.SECONDS))
    }

    @Test
    fun aPortAlreadyTakenIsOneSentenceAndStatusOne() {
        ServerSocket(port, 1, java.net.InetAddress.getByName("127.0.0.1")).use {
            assertEquals(1, run("relais").get(15, TimeUnit.SECONDS))
        }
        assertTrue("Le port $port est déjà pris" in output.last(), "$output")
    }

    @Test
    fun aSessionThatIsNoLongerValidStopsTheStart() {
        expired = true
        assertEquals(1, run("relais").get(15, TimeUnit.SECONDS))
        assertTrue("connexion <adresse>" in output.last(), "$output")
    }

    @Test
    fun aSessionThatEndsWhileRunningIsSaidAndTheRelayGoesOn() {
        FileStore(directory).save(Stored("http://127.0.0.1:${server.port}", "s", "t", System.currentTimeMillis() / 1000 + 100, "r"))
        refreshRefused = true
        // Valid for the start, not for a call, which asks for five minutes.
        val done = run("relais")
        said("Relais prêt")
        val page = Page()
        assertTrue(page.connectBlocking(5, TimeUnit.SECONDS))
        page.send("""{"type":"hello","version":1,"session":"p"}""")
        page.until("messages")
        page.send("""{"type":"start","turn":1}""")
        page.send(ByteBuffer.allocate(3204).order(ByteOrder.LITTLE_ENDIAN).putInt(1).array())
        page.send("""{"type":"send","turn":1}""")
        assertTrue("session_expired" in page.until("failed"))
        said("Arrêtez le relais")
        assertTrue(!done.isDone)
        stop.complete(Unit)
        done.get(15, TimeUnit.SECONDS)
        assertEquals(1, output.count { "Arrêtez le relais" in it }, "$output")
    }

    @Test
    fun aConfiguredModelThatIsNotListedGivesOneWarning() {
        Files.writeString(directory.resolve("reglages.json"), """{"modele":"gone"}""")
        val done = run("relais")
        said("Relais prêt")
        assertEquals(1, output.count { "gone" in it && "liste" in it }, "$output")
        stop.complete(Unit)
        assertEquals(0, done.get(15, TimeUnit.SECONDS))
    }

    @Test
    fun invalidSettingsStopTheStartAndAreKept() {
        Files.writeString(directory.resolve("reglages.json"), "{")
        assertEquals(1, run("relais").get(15, TimeUnit.SECONDS))
        assertTrue("reglages.json" in output.last())
        assertEquals("{", Files.readString(directory.resolve("reglages.json")))
    }

    @Test
    fun helpListsEveryCommand() {
        assertEquals(0, run("--help").get(5, TimeUnit.SECONDS))
        for (name in listOf("relais", "connexion", "etat", "deconnexion", "modeles", "essai")) {
            assertTrue(Regex("(?m)^  $name\\b").containsMatchIn(output.joinToString("\n")), name)
        }
    }
}
