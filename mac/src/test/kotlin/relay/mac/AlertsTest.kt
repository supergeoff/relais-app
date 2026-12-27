package relay.mac

import java.nio.file.Files
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import relay.account.Session
import relay.account.SessionExpired
import relay.account.Stored
import relay.webui.Live
import relay.webui.WebUi

private const val FIRST = "aaaaaaaa-1111"
private const val SECOND = "bbbbbbbb-2222"
private const val AT = "10:00:00"

private const val PERMISSION =
    """{"type":"function_call","call_id":"c1","name":"secret_tool","status":"pending","arguments":"{\"command\":\"secret echo\"}"}"""

private fun questions(options: String = """[{"label":"secret one","description":"secret d"},{"label":"secret two"}]""", other: Boolean = true) =
    """{"type":"function_call","call_id":"c2","name":"ask_user","status":"pending","arguments":{"allow_other":$other,"questions":[
    {"id":"q1","question":"secret question","options":$options},{"id":"q2","question":"secret more","options":$options}]}}"""

private fun response(body: String, code: Int = 200) = MockResponse.Builder().code(code).body(body).build()

/** The chats, the list of those that wait and the socket of one Open WebUI. */
private class Alerting : Dispatcher() {
    class Chat(val call: String?, val title: String, val listed: Boolean, val message: String)

    val chats = LinkedHashMap<String, Chat>()
    val resolved = CopyOnWriteArrayList<Pair<String, String>>()
    val reads = CopyOnWriteArrayList<String>()
    val sockets = LinkedBlockingQueue<WebSocket>()
    @Volatile var resolveCode = 200
    @Volatile var chatCode = 200
    @Volatile var waitingCode = 200
    val listings = java.util.concurrent.atomic.AtomicInteger()

    fun chat(id: String, call: String?, title: String = "Essai badge secret", listed: Boolean = true, message: String = "m") {
        chats[id] = Chat(call, title, listed, message)
    }

    override fun dispatch(request: RecordedRequest): MockResponse {
        val path = request.url.encodedPath
        if (path.startsWith("/ws/")) return MockResponse.Builder().webSocketUpgrade(socket()).build()
        if (path == "/api/v1/activity/waiting") {
            val items = chats.filterValues { it.call != null && it.listed }.keys.joinToString(",") { """{"id":"$it"}""" }
            listings.incrementAndGet()
            return response("""{"items":[$items]}""", waitingCode)
        }
        if (path.endsWith("/sessions/refresh")) return response("{}", 401)
        if (path.endsWith("/resolve")) {
            resolved += path to request.body!!.utf8()
            return response("""{"status":true}""", resolveCode)
        }
        val id = path.substringAfterLast('/')
        reads += id
        val chat = chats.getValue(id)
        return response(
            """{"id":"$id","title":"${chat.title}","chat":{"history":{"currentId":"${chat.message}","messages":{"${chat.message}":
            {"id":"${chat.message}","parentId":null,"role":"assistant","content":"secret text","done":false,"output":[${chat.call.orEmpty()}]}}}}}""",
            chatCode,
        )
    }

    private fun socket() = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            webSocket.send("""0{"pingInterval":25000,"pingTimeout":20000}""")
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            if (text.startsWith("40")) webSocket.send("""40{"sid":"s"}""")
            if (text.startsWith("420")) {
                webSocket.send("""430[{"id":"u"}]""")
                sockets.add(webSocket)
            }
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(1000, null)
        }
    }
}

class AlertsTest {
    private val directory = Files.createTempDirectory("alerts-test")
    private val server = MockWebServer()
    private val alerting = Alerting()
    private val lines = CopyOnWriteArrayList<String>()
    private val clock = Clock.fixed(Instant.parse("2026-12-27T10:00:00Z"), ZoneOffset.UTC)
    private val http = OkHttpClient()
    private lateinit var session: Session
    private lateinit var web: WebUi

    @BeforeTest
    fun start() {
        server.dispatcher = alerting
        server.start()
        val store = FileStore(directory)
        store.save(Stored(server.url("/").toString().trimEnd('/'), "s", "secret-token", 9_999_999_999, "secret-refresh"))
        session = Session(store, http, clock)
        web = WebUi(session, http, clock, { "id" })
    }

    @AfterTest
    fun stop() {
        server.close()
        directory.toFile().deleteRecursively()
    }

    private fun answer(action: String) = runBlocking { reply(web, action, { lines.add(it) }) }

    private fun listening(action: String? = null, block: suspend Listening.() -> Unit) = runBlocking {
        val job = launch(Dispatchers.IO) { alerts(Live(session, http) { System.nanoTime() / 1_000_000 }, web, clock, { lines.add(it) }, action) }
        try {
            withTimeout(20_000) { Listening().block() }
        } finally {
            job.cancelAndJoin()
        }
        assertTrue(lines.none { "secret" in it || "127.0.0.1" in it }, lines.toString())
    }

    private inner class Listening {
        fun socket(): WebSocket = alerting.sockets.poll(10, TimeUnit.SECONDS)!!

        /** The socket, once the list of those that wait was read: what comes next is not in it. */
        suspend fun joined(): WebSocket {
            val socket = socket()
            while (alerting.listings.get() == 0) delay(5)
            lines(1)
            return socket
        }

        suspend fun lines(count: Int) {
            while (lines.size < count) delay(5)
        }

        fun WebSocket.signal(chat: String, type: String, data: String) {
            send("""42["events",{"chat_id":"$chat","data":{"type":"$type","data":$data}}]""")
        }

        fun WebSocket.blocked(chat: String) = signal(chat, "chat:active", """{"pending_approval":true}""")
    }

    @Test
    fun eachSignalIsALineAndOnlyBlockedAndOutputReadTheChatAgain() {
        alerting.chat(FIRST, null)
        listening {
            val socket = joined()
            alerting.chat(FIRST, questions())
            socket.blocked(FIRST)
            lines(3)
            alerting.chat(FIRST, PERMISSION)
            socket.signal(FIRST, "chat:completion", """{"output":[]}""")
            lines(5)
            alerting.chat(FIRST, null)
            socket.blocked(FIRST)
            lines(7)
            socket.signal(FIRST, "chat:completion", """{"done":true}""")
            socket.signal(FIRST, "chat:message:error", "{}")
            lines(9)
        }
        assertEquals(
            listOf(
                "$AT connecté",
                "$AT bloqué aaaaaaaa",
                "$AT aaaaaaaa : question (2)",
                "$AT sortie aaaaaaaa",
                "$AT aaaaaaaa : autorisation",
                "$AT bloqué aaaaaaaa",
                "$AT aaaaaaaa : demande illisible ou déjà traitée",
                "$AT terminé aaaaaaaa",
                "$AT erreur aaaaaaaa",
            ),
            lines.toList(),
        )
        assertEquals(3, alerting.reads.size)
    }

    @Test
    fun aRequestThatArrivedDuringACutIsShownAfterTheNextJoin() {
        listening {
            val socket = joined()
            alerting.chat(FIRST, PERMISSION)
            socket.close(1000, null)
            lines(4)
        }
        assertEquals(listOf("$AT connecté", "$AT coupure", "$AT connecté", "$AT aaaaaaaa : autorisation"), lines.toList())
    }

    @Test
    fun aReadThatFailsDoesNotEndTheListening() {
        alerting.waitingCode = 500
        listening {
            val socket = socket()
            lines(2)
            alerting.chat(FIRST, PERMISSION)
            alerting.chatCode = 502
            socket.blocked(FIRST)
            lines(4)
            alerting.chatCode = 200
            socket.blocked(FIRST)
            lines(6)
        }
        assertEquals("$AT lecture des demandes impossible (HTTP 500)", lines[1])
        assertEquals("$AT aaaaaaaa : lecture impossible (HTTP 502)", lines[3])
        assertEquals("$AT aaaaaaaa : autorisation", lines[5])
    }

    @Test
    fun whileListeningEachArrivingRequestIsAnsweredOnce() {
        listening("autoriser") {
            val socket = joined()
            alerting.chat(FIRST, PERMISSION)
            socket.blocked(FIRST)
            lines(4)
            socket.blocked(FIRST)
            lines(6)
        }
        assertEquals("$AT réponse envoyée aaaaaaaa", lines[3])
        assertEquals(1, alerting.resolved.size)
    }

    @Test
    fun whileListeningAnAnswerThatFailsIsNotSentAgain() {
        alerting.resolveCode = 500
        listening("autoriser") {
            val socket = joined()
            alerting.chat(FIRST, PERMISSION)
            socket.blocked(FIRST)
            lines(4)
            socket.blocked(FIRST)
            lines(6)
        }
        assertEquals("$AT aaaaaaaa : réponse non confirmée (HTTP 500)", lines[3])
        assertEquals(1, alerting.resolved.size)
    }

    @Test
    fun whileListeningTheSameRefusalsApply() {
        listening("autoriser") {
            val socket = joined()
            alerting.chat(FIRST, PERMISSION, title = "secret")
            socket.blocked(FIRST)
            lines(4)
        }
        assertEquals("$AT Refusé : le titre de la conversation ne commence pas par « Essai badge ».", lines[3])
        assertEquals(0, alerting.resolved.size)
    }

    @Test
    fun eachActionSendsItsDecision() {
        val path = "/api/v1/chats/$FIRST/messages/m/resolve"
        alerting.chat(FIRST, questions())
        assertEquals(0, answer("premier"))
        assertEquals(0, answer("autre"))
        alerting.chat(FIRST, PERMISSION)
        assertEquals(0, answer("autoriser"))
        assertEquals(0, answer("refuser"))
        val option = """{"type":"option","option_index":0,"label":"secret one","description":"secret d"}"""
        val other = """{"type":"other","text":"Essai du badge"}"""
        assertEquals(
            listOf(
                path to """{"call_id":"c2","action":"answer","answers":{"q1":$option,"q2":$option}}""",
                path to """{"call_id":"c2","action":"answer","answers":{"q1":$other,"q2":$other}}""",
                path to """{"call_id":"c1","action":"approve"}""",
                path to """{"call_id":"c1","action":"reject"}""",
            ),
            alerting.resolved.toList(),
        )
        assertEquals(List(4) { "réponse envoyée aaaaaaaa" }, lines.toList())
    }

    @Test
    fun aRequestAlreadyHandledIsNotAnError() {
        alerting.chat(FIRST, PERMISSION)
        alerting.resolveCode = 409
        assertEquals(0, answer("autoriser"))
        assertEquals(listOf("déjà traité aaaaaaaa"), lines.toList())
    }

    @Test
    fun noRequestOrSeveralSendNothing() {
        assertEquals(1, answer("autoriser"))
        alerting.chat(FIRST, PERMISSION)
        alerting.chat(SECOND, PERMISSION)
        assertEquals(1, answer("autoriser"))
        assertEquals(listOf("Refusé : aucune demande en attente.", "Refusé : plusieurs demandes en attente."), lines.toList())
        assertEquals(0, alerting.resolved.size)
    }

    @Test
    fun aChatThatIsNotATrialIsLeftAlone() {
        alerting.chat(FIRST, PERMISSION, title = "secret")
        assertEquals(1, answer("autoriser"))
        assertEquals(listOf("Refusé : le titre de la conversation ne commence pas par « Essai badge »."), lines.toList())
        assertEquals(0, alerting.resolved.size)
    }

    @Test
    fun anActionThatDoesNotFitTheRequestSendsNothing() {
        fun refused(call: String, vararg actions: String) {
            alerting.chat(FIRST, call)
            actions.forEach { assertEquals(1, answer(it), it) }
        }
        refused(PERMISSION, "premier", "autre")
        refused(questions(), "autoriser", "refuser")
        refused(questions(options = "[]"), "premier")
        refused(questions(other = false), "autre")
        assertEquals(List(6) { "Refusé : cette action ne correspond pas à la demande." }, lines.toList())
        assertEquals(0, alerting.resolved.size)
    }

    @Test
    fun anOutputReadsAChatOnlyWhileSomethingWaitsInIt() {
        alerting.chat(FIRST, null)
        listening {
            val socket = joined()
            fun output() = socket.signal(FIRST, "chat:completion", """{"output":[]}""")
            output()
            socket.signal(FIRST, "chat:completion", """{"done":true}""")
            lines(3)
            assertEquals(0, alerting.reads.size)
            alerting.chat(FIRST, PERMISSION)
            socket.blocked(FIRST)
            lines(5)
            alerting.chat(FIRST, null)
            output()
            lines(7)
            assertEquals("$AT aaaaaaaa : plus rien en attente", lines[6])
            assertEquals(2, alerting.reads.size)
            output()
            socket.signal(FIRST, "chat:completion", """{"done":true}""")
            lines(9)
            assertEquals(2, alerting.reads.size)
        }
    }

    @Test
    fun aChatListedAtTheJoinIsReadAgainOnItsOutput() {
        alerting.chat(FIRST, PERMISSION)
        listening {
            val socket = socket()
            lines(2)
            socket.signal(FIRST, "chat:completion", """{"output":[]}""")
            lines(4)
            assertEquals(2, alerting.reads.size)
        }
    }

    private fun refusedWhileListening(action: String, line: String, arrive: () -> Unit) {
        listening(action) {
            val socket = joined()
            arrive()
            socket.blocked(FIRST)
            lines(4)
        }
        assertEquals("$AT Refusé : $line.", lines[3])
        assertEquals(0, alerting.resolved.size)
    }

    @Test
    fun whileListeningSeveralRequestsSendNothing() = refusedWhileListening("autoriser", "plusieurs demandes en attente") {
        alerting.chat(FIRST, PERMISSION)
        alerting.chat(SECOND, PERMISSION)
    }

    @Test
    fun whileListeningAWrongActionSendsNothing() =
        refusedWhileListening("premier", "cette action ne correspond pas à la demande") { alerting.chat(FIRST, PERMISSION) }

    @Test
    fun whileListeningOnlyTheDisplayedRequestIsAnswered() =
        refusedWhileListening("autoriser", "la demande en attente n'est pas celle affichée") {
            alerting.chat(FIRST, PERMISSION, listed = false)
            alerting.chat(SECOND, PERMISSION)
        }

    @Test
    fun aReadThatFailsBeforeTheAnswerSaysThatNothingWasSent() {
        listening("autoriser") {
            val socket = joined()
            alerting.chat(FIRST, PERMISSION)
            alerting.waitingCode = 500
            socket.blocked(FIRST)
            lines(4)
        }
        assertEquals("$AT aaaaaaaa : rien envoyé, lecture impossible (HTTP 500)", lines[3])
        assertEquals(0, alerting.resolved.size)
    }

    @Test
    fun aTitleThatOnlyContainsTheTrialMarkIsRefused() {
        alerting.chat(FIRST, PERMISSION, title = "secret Essai badge")
        assertEquals(1, answer("autoriser"))
        assertEquals(listOf("Refusé : le titre de la conversation ne commence pas par « Essai badge »."), lines.toList())
        assertEquals(0, alerting.resolved.size)
    }

    @Test
    fun twoCallsOfOneChatAreAnsweredInTurnEachOnce() {
        val second = PERMISSION.replace("c1", "c3")
        listening("autoriser") {
            val socket = joined()
            alerting.chat(FIRST, "$PERMISSION,$second")
            socket.blocked(FIRST)
            lines(4)
            alerting.chat(FIRST, PERMISSION.replace("pending", "completed") + ",$second")
            socket.signal(FIRST, "chat:completion", """{"output":[]}""")
            lines(7)
            socket.blocked(FIRST)
            lines(9)
        }
        assertEquals(
            listOf("""{"call_id":"c1","action":"approve"}""", """{"call_id":"c3","action":"approve"}"""),
            alerting.resolved.map { it.second },
        )
    }

    @Test
    fun anExpiredSessionEndsTheListening() {
        FileStore(directory).save(Stored(server.url("/").toString().trimEnd('/'), "s", "secret-token", 1, "secret-refresh"))
        assertFailsWith<SessionExpired> {
            runBlocking { withTimeout(10_000) { alerts(Live(session, http) { System.nanoTime() / 1_000_000 }, web, clock, { lines.add(it) }) } }
        }
    }

    @Test
    fun theSameCallIdInALaterMessageIsAnotherRequest() {
        listening("autoriser") {
            val socket = joined()
            alerting.chat(FIRST, PERMISSION)
            socket.blocked(FIRST)
            lines(4)
            alerting.chat(FIRST, PERMISSION, message = "m2")
            socket.blocked(FIRST)
            lines(7)
        }
        assertEquals(
            listOf("m", "m2").map { "/api/v1/chats/$FIRST/messages/$it/resolve" },
            alerting.resolved.map { it.first },
        )
    }

    @Test
    fun theSameCallIdInALaterMessageIsNotTheDisplayedRequest() {
        alerting.chat(FIRST, PERMISSION, message = "m2")
        val status = runBlocking {
            reply(web, "autoriser", { lines.add(it) }, expected = Triple(FIRST, "m", "c1"))
        }
        assertEquals(1, status)
        assertEquals(listOf("Refusé : la demande en attente n'est pas celle affichée."), lines.toList())
        assertEquals(0, alerting.resolved.size)
    }

    @Test
    fun aListedChatWhoseQuestionCannotBeReadIsSaidSo() {
        alerting.chat(FIRST, questions(options = """[{"secret":1}]"""))
        listening {
            socket()
            lines(2)
        }
        assertEquals("$AT aaaaaaaa : demande illisible ou déjà traitée", lines[1])
    }

    @Test
    fun aChatThatEndedOrFailedIsNotReadOnItsOutput() {
        alerting.chat(FIRST, null)
        listening {
            val socket = joined()
            alerting.chat(FIRST, PERMISSION)
            listOf("chat:completion" to """{"done":true}""", "chat:message:error" to "{}").forEachIndexed { index, (type, data) ->
                val start = 1 + index * 5
                socket.blocked(FIRST)
                lines(start + 2)
                socket.signal(FIRST, type, data)
                socket.signal(FIRST, "chat:completion", """{"output":[]}""")
                // The next line shows that the output was dealt with.
                socket.signal(SECOND, "chat:completion", """{"done":true}""")
                lines(start + 5)
                assertEquals(index + 1, alerting.reads.size)
            }
        }
    }

    @Test
    fun aChatReadInThePageIsStillFollowed() {
        alerting.chat(FIRST, null)
        listening {
            val socket = joined()
            alerting.chat(FIRST, PERMISSION)
            socket.blocked(FIRST)
            lines(3)
            socket.signal(FIRST, "chat:list", """{"chat_id":"$FIRST","last_read_at":1700000000}""")
            alerting.chat(FIRST, null)
            socket.signal(FIRST, "chat:completion", """{"output":[]}""")
            lines(5)
        }
        assertEquals(listOf("$AT sortie aaaaaaaa", "$AT aaaaaaaa : plus rien en attente"), lines.drop(3))
    }
}
