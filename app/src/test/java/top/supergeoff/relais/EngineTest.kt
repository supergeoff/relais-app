package top.supergeoff.relais

import java.io.IOException
import java.net.Socket
import java.time.Clock
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import relay.Cue
import relay.account.SessionStore
import relay.account.Stored
import relay.account.reply
import relay.call.FakeSocket
import relay.call.Speaker
import relay.call.kind
import relay.call.value
import relay.link.Failure
import relay.link.FromPhone
import relay.link.ToPhone
import relay.webui.FakeWebUi
import relay.webui.LiveEvent

private const val SESSION = "0b6f7c2e-3d1a-4f57-9a0e-2c5d8b1e4a90"
private const val PATIENCE = 15_000L

internal class Store : SessionStore {
    @Volatile var value: Stored? = null
    @Volatile var broken = false
    override fun load() = value
    override fun save(value: Stored) {
        if (broken) throw IOException("full")
        this.value = value
    }
    override fun clear() {
        value = null
    }
}

internal class Quiet : Speaker {
    val played = AtomicInteger()
    val stops = AtomicInteger()
    /** The end of what is played is then never told. */
    @Volatile var holding = false
    override fun play(pcm24k: ByteArray) {
        played.addAndGet(pcm24k.size / 2)
        if (!holding) idle.tryEmit(Unit)
    }
    override fun stop() {
        stops.incrementAndGet()
    }
    override fun playedSamples() = if (holding) 0 else played.get().toLong()
    override val available = true
    override val idle = MutableSharedFlow<Unit>(extraBufferCapacity = 64)
}

internal class Recorder : Badge {
    val all = CopyOnWriteArrayList<FromPhone>()
    private val arrived = Channel<FromPhone>(Channel.UNLIMITED)
    override fun send(message: FromPhone) {
        all += message
        arrived.trySend(message)
    }

    suspend inline fun <reified T : FromPhone> next(): T = withTimeout(PATIENCE) {
        var message = arrived.receive()
        while (message !is T) message = arrived.receive()
        message
    }
}

/** Open WebUI, its sign-in and its voice calls. */
internal class Server(val web: FakeWebUi) : Dispatcher() {
    val revoked = CopyOnWriteArrayList<String>()
    val models = CopyOnWriteArrayList<String>()
    val sockets = CopyOnWriteArrayList<FakeSocket>()
    val redirects = CopyOnWriteArrayList<String>()
    /** The connections of [relay.webui.Live]. */
    val lives = CopyOnWriteArrayList<LiveSide>()
    /** The connections then never join the account. */
    @Volatile var refusesJoins = false
    @Volatile var states = CopyOnWriteArrayList<String>()
    @Volatile var refreshStatus = 200
    @Volatile var version = "0.14.3"
    @Volatile var delegates = false
    /** A question is then heard, and never answered. */
    @Volatile var silent = false
    private val signIns = AtomicInteger()

    override fun dispatch(request: RecordedRequest): MockResponse {
        val path = request.target.substringBefore('?')
        fun field(name: String) =
            kotlinx.serialization.json.Json.parseToJsonElement(request.body!!.utf8())
                .let { it as kotlinx.serialization.json.JsonObject }[name]!!
                .let { it as kotlinx.serialization.json.JsonPrimitive }.content
        return when {
            path == "/api/v1/auths/sessions/requests" -> {
                redirects += field("redirect_uri")
                states += field("state")
                reply("""{"session_id":"$SESSION"}""")
            }
            path == "/api/v1/auths/sessions/exchange" -> {
                val n = signIns.incrementAndGet()
                reply(
                    """{"session_id":"session-$n","token":"access-$n","expires_at":4102444800,"refresh_token":"refresh-$n"}""",
                )
            }
            path == "/api/v1/auths/sessions/refresh" -> reply("{}", refreshStatus)
            path.startsWith("/api/v1/auths/sessions/") && request.method == "DELETE" -> {
                revoked += path.substringAfterLast('/')
                reply("{}")
            }
            path == "/api/version" -> reply("""{"version":"$version"}""")
            path == "/api/models" -> reply("""{"data":[{"id":"m"},{"id":"n"}]}""")
            path == "/api/v1/audio/realtime" -> socket().response()
            path == "/ws/socket.io/" -> {
                val side = LiveSide(refusesJoins, lives.lastOrNull()?.ended)
                lives += side
                side.response()
            }
            path == "/api/v1/chats/new" -> {
                // The fake answers "m" for the model of any chat: the one a new chat is made with is kept here.
                models += Regex(""""models":\["([^"]*)"]""").find(request.body!!.utf8())!!.groupValues[1]
                web.dispatch(request)
            }
            else -> web.dispatch(request)
        }
    }

    private fun socket() = FakeSocket { server ->
        var items = 0
        var heard = false
        server.onCommand = { command ->
            if (command.kind() == "input_audio_buffer.append" && !heard) {
                heard = true
                server.hear("i${++items}-${sockets.size}", "Why?")
            }
            if (command.kind() == "bridge.respond" && "item_id" in command && !silent) {
                heard = false
                val item = command.value("item_id")
                server.created("r-$item", "input_item_id" to item)
                if (delegates) server.delegate("r-$item", "call-$item", "x") else server.speak("r-$item", "Because.")
                server.done("r-$item")
            }
        }
    }.also { sockets += it }
}

/** The signals of the server: it accepts every join. */
internal class LiveSide(private val silent: Boolean, val previousEnded: Boolean?) : WebSocketListener() {
    @Volatile var socket: WebSocket? = null
    @Volatile var ended = false
    @Volatile var joined = false

    fun response() = MockResponse.Builder().webSocketUpgrade(this).build()

    fun blocked(chat: String) {
        socket!!.send(
            """42["events",{"chat_id":"$chat","data":{"type":"chat:active","data":{"pending_approval":true}}}]""",
        )
    }

    override fun onOpen(webSocket: WebSocket, response: Response) {
        socket = webSocket
        webSocket.send("""0{"sid":"e","upgrades":[],"pingInterval":25000,"pingTimeout":20000}""")
    }

    override fun onMessage(webSocket: WebSocket, text: String) {
        if (text.startsWith("40")) webSocket.send("""40{"sid":"s"}""")
        if (silent) return
        if (text.startsWith("42")) {
            webSocket.send("43" + text.drop(2).takeWhile(Char::isDigit) + """[{"id":"u"}]""")
            joined = true
        }
    }

    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
        webSocket.close(1000, null)
        ended = true
    }

    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
        ended = true
    }
}

class EngineTest {
    private val web = FakeWebUi()
    private val fake = Server(web)
    private val server = MockWebServer()
    private val http = OkHttpClient()
    private val store = Store()
    private val preferences = MemoryPreferences()
    private val settings = Settings(preferences)
    private val speaker = Quiet()
    private val ended = AtomicInteger()
    private val cues = CopyOnWriteArrayList<Cue>()
    /** [Quiet.stops] when the last call was reported ended. */
    private val stopsAtEnd = AtomicInteger()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default.limitedParallelism(1))
    private val notices = CopyOnWriteArrayList<Notice>()

    @Before
    fun start() {
        server.dispatcher = fake
        server.start()
    }

    @After
    fun stop() {
        scope.cancel()
        server.close()
    }

    private val address get() = "http://127.0.0.1:${server.port}"

    private fun engine(): Engine {
        val engine = Engine(
            scope, http, Clock.systemUTC(), store, settings, speaker,
            attach = { it.output(discreet) },
            callEnded = {
                stopsAtEnd.set(speaker.stops.get())
                ended.incrementAndGet()
            },
            onCue = { cues += it },
            audible = { audible },
            onLive = { heard += it },
        )
        scope.launch(start = CoroutineStart.UNDISPATCHED) { engine.events.collect { notices += it } }
        return engine
    }

    private var discreet = false
    private fun told() = notices.filter { it != Notice.Cleared }
    private var audible = true
    private val heard = CopyOnWriteArrayList<LiveEvent>()

    private suspend fun live(connection: Int): LiveSide {
        until { fake.lives.size > connection && fake.lives[connection].joined }
        return fake.lives[connection]
    }

    /**
     * The connection that stays after a sign-in, which makes one with the new account and one more once
     * its name is known. A slow machine ends the first of the two before it joins.
     */
    private suspend fun settledLive(): LiveSide = withTimeout(PATIENCE) {
        var last: LiveSide? = null
        while (last == null) {
            val count = fake.lives.size
            delay(500)
            val sides = fake.lives.toList()
            last = sides.last().takeIf { side ->
                sides.size == count && count > 1 && side.joined && !side.ended && sides.dropLast(1).all { it.ended }
            }
        }
        last
    }

    private fun pending(chat: String) =
        web.block(chat, """{"type":"function_call","call_id":"t","name":"x","arguments":"{}","status":"pending"}""")

    @Test
    fun live_runs_only_with_an_account_and_a_badge() = runBlocking<Unit> {
        val nobody = engine()
        nobody.watch(true)
        delay(300)
        assertTrue(fake.lives.isEmpty())
        signedIn()
        val engine = engine()
        delay(300)
        assertTrue(fake.lives.isEmpty())
        engine.watch(true)
        val side = live(0)
        until { LiveEvent.Joined in heard }
        assertTrue(engine.live.value)
        engine.watch(false)
        until { side.ended }
        assertFalse(engine.live.value)
        delay(200)
        assertEquals(1, fake.lives.size)
    }

    @Test
    fun another_account_stops_the_old_connection() = runBlocking<Unit> {
        signedIn()
        val engine = engine()
        engine.watch(true)
        val first = live(0)
        engine.signInNow()
        until { first.ended }
        val last = settledLive()
        val count = fake.lives.size
        engine.signOut()
        until { last.ended }
        delay(200)
        assertEquals(count, fake.lives.size)
        assertFalse(engine.live.value)
    }

    @Test
    fun the_network_back_starts_again() = runBlocking<Unit> {
        signedIn()
        val engine = engine()
        engine.networkBack()
        engine.watch(true)
        val first = live(0)
        engine.networkBack()
        until { first.ended }
        assertEquals(true, live(1).previousEnded)
        delay(200)
        assertEquals(2, fake.lives.size)
        assertTrue(engine.live.value)
    }

    private suspend fun Engine.askUntilAnApprovalWaits(badge: Recorder) {
        fake.delegates = true
        ask(take(badge, "s1"), 1)
        until { web.asked.isNotEmpty() }
        web.tool(web.messages().last().getValue("id").toString().trim('"'), "pending")
        badge.next<FromPhone.Approval>()
    }

    @Test
    fun the_call_tells_no_approval_while_the_signals_are_joined() = runBlocking<Unit> {
        signedIn()
        val engine = engine()
        engine.watch(true)
        live(0)
        until { LiveEvent.Joined in heard }
        engine.askUntilAnApprovalWaits(Recorder())
        delay(500)
        assertTrue(notices.isEmpty())
    }

    @Test
    fun the_call_tells_an_approval_while_the_signals_are_not_joined() = runBlocking<Unit> {
        signedIn()
        fake.refusesJoins = true
        val engine = engine()
        engine.watch(true)
        until { fake.lives.isNotEmpty() }
        engine.askUntilAnApprovalWaits(Recorder())
        until { notices.isNotEmpty() }
        assertEquals(listOf<Notice>(Notice.Approve("$address/c/chat1")), notices.toList())
    }

    @Test
    fun a_call_is_told_while_it_is_open() = runBlocking<Unit> {
        signedIn()
        val engine = engine()
        val badge = Recorder()
        val link = engine.take(badge, "s1")
        assertFalse(engine.calling.value)
        engine.ask(link, 1)
        badge.next<FromPhone.Answer>()
        assertTrue(engine.calling.value)
        engine.receive(link, ToPhone.NewConversation)
        until { !engine.calling.value }
    }

    @Test
    fun leaving_an_account_clears_the_approval_notices() = runBlocking<Unit> {
        signedIn()
        val engine = engine()
        engine.signInNow()
        until { Notice.Cleared in notices }
        notices.clear()
        engine.signOut()
        until { Notice.Cleared in notices }
    }

    @Test
    fun an_unreached_request_notifies_then_goes() = runBlocking<Unit> {
        signedIn()
        val engine = engine()
        engine.watch(true)
        val badge = Recorder()
        val link = engine.take(badge, "s1")
        val side = live(0)
        pending("waits")
        side.blocked("waits")
        val alert = badge.next<FromPhone.Alert>()
        assertTrue(notices.isEmpty())
        withTimeout(45_000) { while (notices.isEmpty()) delay(50) }
        assertEquals(listOf<Notice>(Notice.Approve("$address/c/waits")), notices.toList())
        engine.receive(link, ToPhone.AlertReceived(alert.id))
        until { notices.size == 2 }
        assertEquals(Notice.Approved("$address/c/waits"), notices[1])
    }

    @Test
    fun no_alert_sound_when_not_disturbed() = runBlocking<Unit> {
        signedIn()
        audible = false
        val engine = engine()
        engine.watch(true)
        val badge = Recorder()
        engine.take(badge, "s1")
        val side = live(0)
        pending("waits")
        side.blocked("waits")
        assertFalse(badge.next<FromPhone.Alert>().sound)
        delay(200)
        assertFalse(Cue.ALERT in cues)
    }

    @Test
    fun the_last_look_is_kept() = runBlocking<Unit> {
        signedIn()
        val engine = engine()
        engine.take(Recorder(), "s1")
        until { settings.alertsSeen != null }
        // A value that no look of today would write, even within the same second.
        settings.alertsSeen = 123
        engine().take(Recorder(), "s2")
        delay(300)
        assertEquals(123L, settings.alertsSeen)
        engine.signOut()
        until { settings.alertsSeen == null }
    }

    private fun signedIn(expiresAt: Long = 4_102_444_800) {
        store.value = Stored(address, "old-session", "access", expiresAt, "refresh")
        settings.account = "Ann"
        settings.server = address
    }

    private suspend fun until(condition: () -> Boolean) = withTimeout(PATIENCE) { while (!condition()) delay(10) }

    private suspend fun Engine.await(predicate: (Account) -> Boolean) =
        withTimeout(PATIENCE) { account.first(predicate) }

    private fun browse(url: String) = http.newCall(Request.Builder().url(url).build()).execute().use { it.code }

    /** Signs in and approves in the "browser". */
    private suspend fun Engine.signInNow() {
        val asked = fake.redirects.size
        signIn(address)
        await { it is Account.Waiting && fake.redirects.size > asked }
        assertEquals(200, browse("${fake.redirects.last()}?code=c&state=${fake.states.last()}"))
        await { it is Account.In }
    }

    private fun Engine.ask(link: Link, turn: Int) {
        receive(link, ToPhone.Start(turn.toUInt()))
        audio(link, turn, ByteArray(6400) { 1 })
        receive(link, ToPhone.Send(turn.toUInt()))
    }

    @Test
    fun signsInAndKeepsTheAccountName() = runBlocking<Unit> {
        val engine = engine()
        assertEquals(Account.None, engine.account.value)
        engine.signIn(address)
        val waiting = engine.await { it is Account.Waiting } as Account.Waiting
        assertTrue(waiting.url.endsWith("/auth/sessions/$SESSION"))
        browse("${fake.redirects.single()}?code=c&state=${fake.states.single()}")
        assertEquals(Account.In("Ann", address), engine.await { it is Account.In })
        assertEquals("Ann", settings.account)
        assertEquals("0.14.3", withTimeout(PATIENCE) { engine.version.first { it != null } })
    }

    @Test
    fun onlyTheTakesOfTheBadgeAreTold() = runBlocking<Unit> {
        signedIn()
        val engine = engine()
        val trial = Recorder()
        val borrowed = engine.borrow(trial, "trial")!!
        engine.receive(borrowed, ToPhone.Start(1u))
        engine.receive(borrowed, ToPhone.Send(1u))
        engine.leave(borrowed)
        val badge = Recorder()
        val link = engine.take(badge, "s1")
        engine.receive(link, ToPhone.Start(1u))
        engine.receive(link, ToPhone.Start(1u))
        engine.receive(link, ToPhone.Discard(1u))
        until { cues.size >= 2 }
        delay(200)
        assertEquals(listOf(Cue.OPEN, Cue.CANCELLED), cues.toList())
    }

    @Test
    fun anHttpAddressIsRefused() = runBlocking<Unit> {
        val engine = engine()
        engine.signIn("http://chat.example.test")
        val message = withTimeout(PATIENCE) { engine.signInError.first { it != null } }
        assertEquals("Adresse refusée : elle doit commencer par https://", message)
        assertEquals(Account.None, engine.account.value)
    }

    @Test
    fun cancellingClosesTheLocalAddress() = runBlocking<Unit> {
        val engine = engine()
        engine.signIn(address)
        engine.await { it is Account.Waiting }
        val port = fake.redirects.single().toHttpUrl().port
        engine.cancelSignIn()
        engine.await { it == Account.None }
        until {
            try {
                Socket("127.0.0.1", port).close()
                false
            } catch (_: IOException) {
                true
            }
        }
        assertNull(store.value)
        assertNull(engine.signInError.value)
    }

    @Test
    fun aSecondSignInRevokesTheFirstSession() = runBlocking<Unit> {
        val engine = engine()
        engine.signInNow()
        engine.signInNow()
        until { fake.revoked.isNotEmpty() }
        assertEquals(listOf("session-1"), fake.revoked)
        assertEquals("session-2", store.value!!.sessionId)
        assertTrue(told().isEmpty())
    }

    @Test
    fun anExpiredSessionTellsTheBadge() = runBlocking<Unit> {
        signedIn(expiresAt = 0)
        fake.refreshStatus = 401
        val engine = engine()
        val badge = Recorder()
        val link = engine.take(badge, "s1")
        for (turn in 1..2) {
            engine.ask(link, turn)
            val failed = badge.next<FromPhone.Failed>()
            assertEquals(FromPhone.Failed(turn.toUInt(), Failure.SessionExpired), failed)
        }
        engine.await { it == Account.Expired }
        // A restart still knows that the account is to be reconnected.
        assertEquals(Account.Expired, engine().account.value)
    }

    @Test
    fun signingOutDoesNotNotify() = runBlocking<Unit> {
        signedIn()
        settings.model = "m"
        val engine = engine()
        val badge = Recorder()
        val link = engine.take(badge, "s1")
        badge.next<FromPhone.Conversations>()
        engine.signOut()
        engine.await { it == Account.None }
        engine.ask(link, 1)
        assertEquals(Failure.SessionExpired, badge.next<FromPhone.Failed>().failure)
        until { fake.revoked.isNotEmpty() }
        assertEquals(listOf("old-session"), fake.revoked)
        assertNull(store.value)
        assertNull(settings.account)
        assertNull(settings.model)
        assertEquals(address, settings.server)
        assertTrue(told().isEmpty())
    }

    @Test
    fun anApprovalOpensItsConversation() = runBlocking<Unit> {
        signedIn()
        fake.delegates = true
        val engine = engine()
        val badge = Recorder()
        engine.ask(engine.take(badge, "s1"), 1)
        until { web.asked.isNotEmpty() }
        web.tool(web.messages().last().getValue("id").toString().trim('"'), "pending")
        badge.next<FromPhone.Approval>()
        until { notices.isNotEmpty() }
        assertEquals(listOf<Notice>(Notice.Approve("$address/c/chat1")), notices)
    }

    @Test
    fun startsWithoutNetwork() = runBlocking<Unit> {
        signedIn(expiresAt = 0)
        val engine = engine()
        assertEquals(Account.In("Ann", address), engine.account.value)
        // Something queued after the construction has run: nothing was sent before it.
        engine.cancelSignIn()
        delay(100)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun theModelIsReadAtTheNextConversation() = runBlocking<Unit> {
        signedIn()
        fake.delegates = true
        settings.model = "m"
        val engine = engine()
        val badge = Recorder()
        val link = engine.take(badge, "s1")
        engine.ask(link, 1)
        until { fake.models.size == 1 }
        settings.model = "n"
        engine.receive(link, ToPhone.NewConversation)
        engine.ask(link, 2)
        until { fake.models.size == 2 }
        assertEquals(listOf("m", "n"), fake.models)
        assertEquals(listOf("m", "n"), engine.models())
    }

    @Test
    fun signingOutForgetsTheConversations() = runBlocking<Unit> {
        signedIn()
        web.seed("chat1")
        val engine = engine()
        val badge = Recorder()
        engine.take(badge, "s1")
        var list = badge.next<FromPhone.Conversations>()
        while (list.items.isEmpty()) list = badge.next()
        engine.signOut()
        badge.all.clear()
        // The new account reads nothing: its list is empty until its server answers.
        web.failing += "/api/v1/chats/"
        engine.signInNow()
        until { badge.all.any { it is FromPhone.Conversations } }
        delay(100)
        assertTrue(badge.all.filterIsInstance<FromPhone.Conversations>().all { it.items.isEmpty() })
    }

    @Test
    fun theBadgeCannotChangeTheOutput() = runBlocking<Unit> {
        signedIn()
        discreet = true
        val engine = engine()
        val badge = Recorder()
        val link = engine.take(badge, "s1")
        engine.receive(link, ToPhone.Output(ear = true, speaker = true))
        engine.ask(link, 1)
        badge.next<FromPhone.Answer>()
        assertEquals(0, speaker.played.get())
    }

    @Test
    fun theEndOfEachCallIsReportedOnce() = runBlocking<Unit> {
        signedIn()
        val engine = engine()
        val badge = Recorder()
        val link = engine.take(badge, "s1")
        engine.ask(link, 1)
        badge.next<FromPhone.Answer>()
        assertEquals(0, ended.get())
        engine.receive(link, ToPhone.NewConversation)
        until { ended.get() == 1 }
        // A call that fails.
        web.failing += "/api/v1/chats/"
        store.value = store.value!!.copy(expiresAt = 0)
        engine.ask(link, 2)
        badge.next<FromPhone.Failed>()
        until { ended.get() == 2 }
        // A call open when the account signs out.
        web.failing.clear()
        store.value = store.value!!.copy(expiresAt = 4_102_444_800)
        engine.ask(link, 3)
        badge.next<FromPhone.Answer>()
        engine.signOut()
        until { ended.get() == 3 }
        delay(200)
        assertEquals(3, ended.get())
    }

    @Test
    fun theVersionThatAnswersACallIsKept() = runBlocking<Unit> {
        signedIn()
        fake.version = "0.15.0"
        val engine = engine()
        val badge = Recorder()
        val link = engine.take(badge, "s1")
        // A call that fails proves nothing.
        store.value = store.value!!.copy(expiresAt = 0)
        engine.ask(link, 1)
        badge.next<FromPhone.Failed>()
        delay(200)
        assertNull(settings.calledVersion)
        store.value = store.value!!.copy(expiresAt = 4_102_444_800)
        engine.ask(link, 2)
        badge.next<FromPhone.Answer>()
        until { settings.calledVersion == "0.15.0" }
        assertEquals("0.15.0", engine.version.value)
    }

    @Test
    fun aNewerBadgeReplacesTheOlderOne() = runBlocking<Unit> {
        signedIn()
        val engine = engine()
        val older = Recorder()
        val old = engine.take(older, "s1")
        older.next<FromPhone.Conversations>()
        val newer = Recorder()
        val link = engine.take(newer, "s2")
        newer.next<FromPhone.Conversations>()
        val before = older.all.size
        engine.ask(old, 1)
        engine.leave(old)
        engine.ask(link, 1)
        newer.next<FromPhone.Answer>()
        assertEquals(before, older.all.size)
        assertEquals(1, newer.all.filterIsInstance<FromPhone.Answer>().size)
    }

    private fun links(badge: Recorder) = badge.all.filterIsInstance<FromPhone.Link>().map { it.on }

    @Test
    fun aBadgeThatWaitsForAnAnswerIsToldThatTheAccountChanged() = runBlocking<Unit> {
        signedIn()
        fake.delegates = true
        val engine = engine()
        val badge = Recorder()
        engine.ask(engine.take(badge, "s1"), 1)
        until { web.asked.isNotEmpty() }
        engine.signOut()
        until { links(badge).size == 3 }
        assertEquals(listOf(true, false, true), links(badge))
    }

    private suspend fun approvalAfter(leaving: Engine.(Link) -> Unit) {
        signedIn()
        fake.delegates = true
        val engine = engine()
        val badge = Recorder()
        val link = engine.take(badge, "s1")
        engine.ask(link, 1)
        until { web.asked.isNotEmpty() }
        engine.leaving(link)
        web.tool(web.messages().last().getValue("id").toString().trim('"'), "pending")
        until { notices.isNotEmpty() }
        delay(1_500)
        assertEquals(listOf<Notice>(Notice.Approve("$address/c/chat1")), notices)
    }

    @Test
    fun anApprovalIsNotifiedWhenTheBadgeIsAway() = runBlocking<Unit> { approvalAfter { leave(it) } }

    @Test
    fun anApprovalIsNotifiedAfterTheBadgeChoseAnotherConversation() =
        runBlocking<Unit> { approvalAfter { receive(it, ToPhone.NewConversation) } }

    @Test
    fun aSignOutJustBeforeTheApprovalOfASignInStaysSignedOut() = runBlocking<Unit> {
        signedIn()
        val engine = engine()
        engine.signIn(address)
        engine.await { it is Account.Waiting }
        // The engine is held: the sign-out waits in its queue while the browser's callback saves.
        val held = CountDownLatch(1)
        val release = CountDownLatch(1)
        scope.launch {
            held.countDown()
            release.await()
        }
        held.await()
        engine.signOut()
        browse("${fake.redirects.last()}?code=c&state=${fake.states.last()}")
        release.countDown()
        engine.await { it == Account.None }
        until { fake.revoked.size == 2 }
        delay(200)
        assertEquals(setOf("old-session", "session-1"), fake.revoked.toSet())
        assertEquals(Account.None, engine.account.value)
        assertNull(store.value)
        assertTrue(told().isEmpty())
    }

    @Test
    fun theEndOfACallIsReportedAfterTheVoiceIsSilenced() = runBlocking<Unit> {
        signedIn()
        speaker.holding = true
        val engine = engine()
        val badge = Recorder()
        engine.ask(engine.take(badge, "s1"), 1)
        assertTrue(badge.next<FromPhone.Speaking>().on)
        val before = speaker.stops.get()
        fake.sockets.last().socket.close(1011, null)
        until { ended.get() == 1 }
        assertTrue("the voice was still playing", stopsAtEnd.get() > before)
    }

    @Test
    fun anotherServerForgetsTheChosenModel() = runBlocking<Unit> {
        signedIn()
        settings.model = "n"
        val engine = engine()
        engine.signInNow()
        assertEquals("n", settings.model)
        store.value = store.value!!.copy(server = "http://127.0.0.1:1")
        engine.signInNow()
        assertNull(settings.model)
    }

    @Test
    fun anotherAccountOfTheSameServerForgetsTheChosenModel() = runBlocking<Unit> {
        signedIn()
        settings.account = "Bob"
        settings.model = "n"
        val engine = engine()
        engine.signInNow()
        assertEquals("Ann", settings.account)
        assertNull(settings.model)
    }

    @Test
    fun anotherAccountOfTheSameServerForgetsTheLastLook() = runBlocking<Unit> {
        signedIn()
        settings.account = "Bob"
        settings.alertsSeen = 123
        engine().signInNow()
        until { settings.account == "Ann" }
        assertNull(settings.alertsSeen)
    }

    @Test
    fun anotherAccountIsDatedAgainOnceItsNameIsKnown() = runBlocking<Unit> {
        signedIn()
        settings.account = "Bob"
        settings.alertsSeen = 123
        val engine = engine()
        engine.watch(true)
        engine.take(Recorder(), "s1")
        live(0)
        engine.signInNow()
        until { settings.alertsSeen.let { it != null && it != 123L } }
    }

    @Test
    fun theSameAccountKeepsTheLastLook() = runBlocking<Unit> {
        signedIn()
        settings.alertsSeen = 123
        engine().signInNow()
        delay(300)
        assertEquals(123L, settings.alertsSeen)
    }

    @Test
    fun aReplayDoesNotOutliveTheAccount() = runBlocking<Unit> {
        signedIn()
        discreet = true
        speaker.holding = true
        val engine = engine()
        val badge = Recorder()
        val link = engine.take(badge, "s1")
        engine.ask(link, 1)
        badge.next<FromPhone.Answer>()
        engine.receive(link, ToPhone.Replay)
        until { speaker.played.get() > 0 }
        val before = speaker.stops.get()
        // An output plugged meanwhile: the new phone does not silence the speaker when it is attached.
        discreet = false
        engine.signOut()
        until { speaker.stops.get() > before }
    }

    @Test
    fun aSecondSignInReplacesTheOneThatWaits() = runBlocking<Unit> {
        val engine = engine()
        engine.signIn(address)
        engine.await { it is Account.Waiting }
        engine.signInNow()
        assertEquals("session-1", store.value!!.sessionId)
        val first = fake.redirects.first().toHttpUrl().port
        until {
            try {
                Socket("127.0.0.1", first).close()
                false
            } catch (_: IOException) {
                true
            }
        }
        assertTrue(fake.revoked.isEmpty())
        assertNull(engine.signInError.value)
    }

    @Test
    fun aSessionThatCannotBeSavedKeepsTheEarlierOne() = runBlocking<Unit> {
        signedIn()
        val kept = store.value
        val engine = engine()
        engine.signIn(address)
        engine.await { it is Account.Waiting }
        store.broken = true
        browse("${fake.redirects.last()}?code=c&state=${fake.states.last()}")
        engine.await { it is Account.In }
        assertEquals("La session n'a pas pu être enregistrée sur ce téléphone. Recommence.", engine.signInError.value)
        assertEquals(kept, store.value)
        until { fake.revoked.isNotEmpty() }
        assertEquals(listOf("session-1"), fake.revoked)
    }

    @Test
    fun aSignInWithACallOpenEndsItAndServesTheNewAccount() = runBlocking<Unit> {
        signedIn()
        val engine = engine()
        val badge = Recorder()
        val link = engine.take(badge, "s1")
        engine.ask(link, 1)
        badge.next<FromPhone.Answer>()
        engine.signInNow()
        until { ended.get() == 1 }
        engine.ask(link, 2)
        assertEquals(2u, badge.next<FromPhone.Answer>().turn)
        assertEquals(listOf(true, false, true), links(badge))
        assertEquals(1, ended.get())
    }
}
