package relay.webui

import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import relay.account.FakeClock
import relay.account.ServerUnreachable
import relay.account.MemoryStore
import relay.account.Session
import relay.account.SessionExpired
import relay.account.Stored

private const val OPEN = """0{"sid":"e","upgrades":[],"pingInterval":25000,"pingTimeout":20000}"""
private const val ACCOUNT = """[{"id":"u","name":"n"}]"""

/** One connection as the server sees it. */
private class ServerSide(private val open: String? = OPEN) : WebSocketListener() {
    val frames = LinkedBlockingQueue<String>()

    @Volatile
    var socket: WebSocket? = null

    /** The client closed or dropped the socket. */
    @Volatile
    var ended = false

    fun response() = MockResponse.Builder().webSocketUpgrade(this).build()

    fun send(text: String) {
        socket!!.send(text)
    }

    override fun onOpen(webSocket: WebSocket, response: Response) {
        socket = webSocket
        open?.let(webSocket::send)
    }

    override fun onMessage(webSocket: WebSocket, text: String) {
        frames.add(text)
    }

    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
        webSocket.close(1000, null)
        ended = true
    }

    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
        ended = true
    }
}

/**
 * The network is real and the time is virtual : the clock moves only when a test says so, or it would run
 * past every delay while a frame is still travelling.
 */
@OptIn(ExperimentalCoroutinesApi::class)
private class Rig(val server: MockWebServer) {
    val store = MemoryStore()
    val events = mutableListOf<LiveEvent>()
    val heard = java.util.concurrent.CopyOnWriteArrayList<LiveEvent>()
    var failure: Throwable? = null

    /** The phone's own time: it goes on while the delays of the coroutines are stopped. */
    @Volatile
    var now = 0L
    lateinit var live: Live
    private val time = TestCoroutineScheduler()
    val scope = CoroutineScope(StandardTestDispatcher(time) + Job())

    /** [collector] runs after the event is noted. */
    fun listen(expiresAt: Long = 9_999_999, collector: suspend (LiveEvent) -> Unit = {}) {
        store.value = Stored(server.url("/").toString().trimEnd('/'), "s", "token-1", expiresAt, "refresh-1")
        live = Live(Session(store, OkHttpClient(), FakeClock()), OkHttpClient()) { now }
        scope.launch {
            try {
                live.events(heard::add).collect {
                    events.add(it)
                    collector(it)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (ended: Throwable) {
                failure = ended
            }
        }
    }

    fun advance(millis: Long) {
        time.advanceTimeBy(millis)
        time.runCurrent()
    }

    fun await(what: String, condition: () -> Boolean) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (true) {
            time.runCurrent()
            if (condition()) return
            check(System.nanoTime() < end) { "never happened: $what, events $events, failure $failure" }
            Thread.sleep(2)
        }
    }

    fun ServerSide.received(): String {
        await("a frame from the client") { frames.isNotEmpty() }
        return frames.poll()
    }

    /** Takes the connection up to the first join, acknowledged. */
    fun join(side: ServerSide) {
        assertEquals("""40{"token":"token-1"}""", side.received())
        side.send("""40{"sid":"s"}""")
        assertEquals("""420["user-join",{"auth":{"token":"token-1"}}]""", side.received())
        val before = events.count { it == LiveEvent.Joined }
        side.send("430$ACCOUNT")
        await("joined") { events.count { it == LiveEvent.Joined } > before }
    }

    fun lost() = events.count { it == LiveEvent.Lost }

    /** The link lasts until the second join is acknowledged. */
    fun holds(side: ServerSide) {
        settle(side)
        now += 60_000
        settle(side)
        assertEquals("""421["user-join",{"auth":{"token":"token-1"}}]""", side.received())
        side.send("431$ACCOUNT")
        settle(side)
    }

    /** A ping and its answer : all that was sent before has been read. */
    fun settle(side: ServerSide) {
        side.send("2")
        assertEquals("3", side.received())
    }
}

class LiveTest {
    private fun live(vararg responses: MockResponse, block: Rig.() -> Unit) {
        MockWebServer().use { server ->
            responses.forEach(server::enqueue)
            server.start()
            val rig = Rig(server)
            try {
                rig.block()
            } finally {
                rig.scope.cancel()
                rig.advance(0)
            }
        }
    }

    @Test
    fun a_change_and_a_loss_are_heard_before_they_go_on() {
        val side = ServerSide()
        live(side.response()) {
            listen()
            join(side)
            assertEquals(listOf<LiveEvent>(LiveEvent.Joined), heard.toList())
            // The coroutines are stopped from here: only the thread that reads the socket runs.
            side.send("""42["events",{"chat_id":"c","data":{"type":"chat:active","data":{"pending_approval":true}}}]""")
            fun until(size: Int) {
                val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
                while (heard.size < size) check(System.nanoTime() < end) { "heard $heard" }
            }
            until(2)
            assertEquals(listOf<LiveEvent>(LiveEvent.Joined), events)
            side.socket!!.close(1000, null)
            until(3)
            assertEquals(LiveEvent.Lost, heard[2])
        }
    }

    @Test
    fun joins_with_the_token() {
        val side = ServerSide()
        live(side.response()) {
            listen()
            join(side)
            side.send("431$ACCOUNT")
            settle(side)
            assertEquals(listOf<LiveEvent>(LiveEvent.Joined), events)
            assertEquals("/ws/socket.io/?EIO=4&transport=websocket", server.takeRequest().target)
        }
    }

    @Test
    fun a_ping_renews_the_session() {
        val side = ServerSide()
        live(side.response()) {
            listen()
            join(side)
            // No timer of its own, which a sleeping phone would stop.
            repeat(2) {
                advance(30_000)
                settle(side)
            }
            now = 59_999
            settle(side)
            store.value = store.value!!.copy(accessToken = "token-2")
            // Had the last ping asked for a join, it would be read here instead of the answer.
            settle(side)
            now = 60_000
            settle(side)
            val frame = side.received()
            assertEquals("""421["user-join",{"auth":{"token":"token-2"}}]""", frame)
            assertFalse("heartbeat" in frame)
            settle(side)
            assertEquals(0, lost())
        }
    }

    @Test
    fun a_link_that_is_no_longer_collected_says_nothing_more() {
        val side = ServerSide()
        live(side.response()) {
            listen()
            join(side)
            scope.cancel()
            await("ended") { side.ended }
            Thread.sleep(200)
            assertEquals(listOf<LiveEvent>(LiveEvent.Joined), heard.toList())
        }
    }

    @Test
    fun check_leaves_a_dead_link() {
        val first = ServerSide()
        val second = ServerSide()
        live(first.response(), second.response()) {
            listen()
            live.check()
            join(first)
            settle(first)
            now += 30_000
            live.check()
            settle(first)
            assertEquals(0, lost())
            now += 46_000
            live.check()
            await("lost") { lost() == 1 }
            live.check()
            advance(1_000)
            join(second)
            assertEquals(1, lost())
        }
    }

    @Test
    fun check_hurries_a_retry_that_is_due() {
        val side = ServerSide()
        live(MockResponse.Builder().code(503).build(), side.response()) {
            listen()
            await("lost") { lost() == 1 }
            // The phone slept: the coroutines' time has not moved.
            now = 999
            live.check()
            advance(0)
            Thread.sleep(50)
            assertEquals(1, server.requestCount)
            now = 1_000
            live.check()
            join(side)
        }
    }

    @Test
    fun check_leaves_a_server_that_never_opens() {
        val side = ServerSide(open = null)
        live(side.response()) {
            listen()
            await("the upgrade") { side.socket != null }
            now = 44_999
            live.check()
            advance(0)
            Thread.sleep(50)
            assertEquals(0, lost())
            now = 45_000
            live.check()
            await("lost") { lost() == 1 }
        }
    }

    @Test
    fun a_read_chat_is_told() {
        val side = ServerSide()
        live(side.response()) {
            listen()
            join(side)
            side.send("""42["events",{"data":{"type":"chat:list","data":{"chat_id":"c","last_read_at":1700000000}}}]""")
            settle(side)
            assertEquals(listOf(LiveEvent.Joined, LiveEvent.Changed("c", null, Change.READ)), events)
        }
    }

    @Test
    fun answers_a_ping() {
        val side = ServerSide()
        live(side.response()) {
            listen()
            join(side)
            settle(side)
        }
    }

    @Test
    fun translates_each_signal() {
        val side = ServerSide()
        fun event(type: String, data: String, extra: String = "") =
            """42["events",{"chat_id":"c","message_id":"m"$extra,"data":{"type":"$type","data":$data}}]"""
        fun changed(change: Change) = LiveEvent.Changed("c", "m", change)
        live(side.response()) {
            listen()
            join(side)
            side.send(event("chat:active", """{"active":true,"pending_approval":true}"""))
            side.send(event("chat:active", """{"active":false,"pending_approval":false}"""))
            side.send(event("chat:completion", """{"done":true,"output":[]}"""))
            side.send(event("chat:completion", """{"output":[]}"""))
            side.send("""42["events",{"data":{"type":"chat:list","data":{"chat_id":"other"}}}]""")
            side.send(event("chat:list", "{}"))
            side.send(event("chat:message:error", "{}"))
            side.send("427" + event("chat:message:error", "{}").removePrefix("42"))
            side.send(event("chat:active", """{"active":true}"""))
            side.send(event("chat:completion", """{"content":"x"}"""))
            side.send(event("chat:completion", """{"output":[],"done":false}"""))
            side.send(event("status", """{"done":true}"""))
            side.send(event("chat:message:error", "{}", ""","internal":true"""))
            side.send(event("chat:message:error", "{}", ""","shared":true"""))
            settle(side)
            assertEquals(
                listOf(
                    LiveEvent.Joined,
                    changed(Change.BLOCKED),
                    changed(Change.FINISHED),
                    changed(Change.FINISHED),
                    changed(Change.OUTPUT),
                    LiveEvent.Changed("other", null, Change.FINISHED),
                    changed(Change.FINISHED),
                    changed(Change.FAILED),
                    changed(Change.FAILED),
                    changed(Change.OUTPUT),
                ),
                events,
            )
        }
    }

    @Test
    fun ignores_what_it_cannot_read() {
        val side = ServerSide()
        live(side.response()) {
            listen()
            join(side)
            listOf("42{", """42["events"]""", """42["autre",{}]""", "", "43", """42["events",{"data":4}]""")
                .forEach(side::send)
            settle(side)
            assertEquals(listOf<LiveEvent>(LiveEvent.Joined), events)
        }
    }

    @Test
    fun comes_back_after_a_cut() {
        val delays = listOf(1, 2, 5, 15, 30, 60, 60)
        val refusal = MockResponse.Builder().code(503).build()
        val first = ServerSide()
        val second = ServerSide()
        live(*Array(delays.size) { refusal }, first.response(), second.response()) {
            listen()
            delays.forEachIndexed { index, delay ->
                await("loss ${index + 1}") { lost() == index + 1 }
                advance(delay.seconds.inWholeMilliseconds - 1)
                Thread.sleep(50)
                assertEquals(index + 1, server.requestCount, "too early after $delay s")
                advance(1)
            }
            join(first)
            holds(first)
            first.socket!!.close(1000, null)
            await("the cut") { lost() == delays.size + 1 }
            advance(999)
            Thread.sleep(50)
            assertEquals(delays.size + 1, server.requestCount)
            advance(1)
            join(second)
            assertEquals(2, events.count { it == LiveEvent.Joined })
        }
    }

    @Test
    fun a_link_cut_after_each_join_waits_longer_each_time() {
        val delays = listOf(1, 2, 5, 15, 30, 60, 60)
        val sides = List(delays.size + 1) { ServerSide() }
        live(*sides.map { it.response() }.toTypedArray()) {
            listen()
            delays.forEachIndexed { index, delay ->
                join(sides[index])
                sides[index].socket!!.close(1000, null)
                await("loss ${index + 1}") { lost() == index + 1 }
                advance(delay.seconds.inWholeMilliseconds - 1)
                Thread.sleep(50)
                assertEquals(index + 1, server.requestCount, "too early after $delay s")
                advance(1)
            }
            join(sides.last())
        }
    }

    @Test
    fun a_refused_join_closes_the_connection() {
        listOf("430[null]", "430[]").forEach { refusal ->
            val side = ServerSide()
            live(side.response()) {
                listen()
                side.received()
                side.send("""40{"sid":"s"}""")
                side.received()
                side.send(refusal)
                await("lost") { lost() == 1 }
                assertEquals(listOf<LiveEvent>(LiveEvent.Lost), events)
            }
        }
    }

    @Test
    fun a_close_frame_of_the_server_ends_the_connection() {
        listOf("41", """44{"message":"x"}""").forEach { frame ->
            val side = ServerSide()
            live(side.response()) {
                listen()
                join(side)
                side.send(frame)
                await("lost") { lost() == 1 }
            }
        }
    }

    @Test
    fun leaves_a_silent_server() {
        val side = ServerSide()
        live(side.response()) {
            listen()
            join(side)
            settle(side)
            advance(44_999)
            assertEquals(0, lost())
            advance(1)
            await("lost") { lost() == 1 }
        }
    }

    @Test
    fun leaves_a_server_that_never_opens() {
        val side = ServerSide(open = null)
        live(side.response()) {
            listen()
            await("the upgrade") { side.socket != null }
            advance(45_000)
            await("lost") { lost() == 1 }
        }
    }

    @Test
    fun stops_when_the_session_is_over() {
        val side = ServerSide()
        live(side.response(), MockResponse.Builder().code(401).build()) {
            listen(expiresAt = 0)
            await("the end") { failure != null }
            assertIs<SessionExpired>(assertNotNull(failure))
            assertEquals(emptyList<LiveEvent>(), events)
        }
    }

    @Test
    fun a_failed_renewal_is_a_loss() {
        val side = ServerSide()
        live(side.response(), MockResponse.Builder().code(500).build()) {
            listen(expiresAt = 0)
            await("lost") { lost() == 1 }
            assertEquals(null, failure)
        }
    }

    @Test
    fun a_failure_of_the_collector_reaches_the_caller() {
        val side = ServerSide()
        live(side.response()) {
            listen { if (it == LiveEvent.Joined) throw ServerUnreachable() }
            side.received()
            side.send("""40{"sid":"s"}""")
            side.received()
            side.send("430$ACCOUNT")
            await("the failure") { failure != null }
            assertIs<ServerUnreachable>(failure)
            assertEquals(listOf<LiveEvent>(LiveEvent.Joined), events)
            await("the socket closed") { side.ended }
        }
    }

    @Test
    fun a_ping_is_answered_while_the_collector_is_busy() {
        val side = ServerSide()
        live(side.response()) {
            listen { awaitCancellation() }
            join(side)
            settle(side)
        }
    }

    @Test
    fun cancelling_the_collector_closes_the_socket() {
        val side = ServerSide()
        live(side.response()) {
            listen()
            join(side)
            assertFalse(side.ended)
            scope.cancel()
            await("the socket closed") { side.ended }
        }
    }
}
