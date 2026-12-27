package relay.mac

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.RecordedRequest
import relay.account.reply
import relay.call.FakeRealtime
import relay.call.FakeSocket
import relay.call.kind
import relay.call.pcm
import relay.call.value
import relay.webui.FakeWebUi

/** The real time, plus what the test jumps over. */
class TestClock : Clock() {
    private val jumped = AtomicLong()
    fun advance(seconds: Long) {
        jumped.addAndGet(seconds * 1000)
    }
    /** How often the time of the delays was read: in an idle pause, once per tick of the phone. */
    val reads = AtomicLong()
    fun ticks(): Long {
        reads.incrementAndGet()
        return System.nanoTime() / 1_000_000 + jumped.get()
    }
    override fun instant(): Instant = Instant.ofEpochMilli(System.currentTimeMillis() + jumped.get())
    override fun getZone(): ZoneId = ZoneOffset.UTC
    override fun withZone(zone: ZoneId): Clock = this
}

/** How the voice answers one question: it says [say], then delegates [request] when there is one. */
class Plan(val say: String, val millis: Int = 100, val request: String? = null, val after: String = "secret result spoken")

private const val LOUD = 200
/** 500 ms of silence at 24 kHz end a segment. */
private const val PAUSE = 24_000
/** The silence that the relay adds after `send` leaves in blocks of this size. */
private const val RELAY_SILENCE = 9_600

/** One call: a voice detection on the audio received, then the plans of the test. */
class FakeCall(private val server: FakeServer) {
    val socket = FakeSocket { realtime ->
        this.realtime = realtime
        realtime.onCommand = ::command
    }
    lateinit var realtime: FakeRealtime
        private set
    @Volatile var closed = false
    private var speaking: String? = null
    private var quiet = 0
    private var responses = 0

    /** Bytes of microphone audio received, without the silence that the relay adds. */
    @Volatile var voiceBytes = 0L

    private fun command(command: kotlinx.serialization.json.JsonObject) {
        when (command.kind()) {
            "input_audio_buffer.append" -> hear(command.pcm())
            "bridge.respond" -> if ("item_id" in command) answer(command.value("item_id")) else after(command.value("call_id"))
            "bridge.status" -> say(server.status, 100, null)
            "response.cancel", "conversation.item.truncate", "bridge.context", "bridge.result", "bridge.ping" -> Unit
            else -> server.problems += "unexpected ${command.kind()}"
        }
    }

    private fun hear(pcm: ByteArray) {
        val samples = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        val loud = (0 until samples.limit()).any { abs(samples.get(it).toInt()) > LOUD }
        if (pcm.size != RELAY_SILENCE || loud) voiceBytes += pcm.size
        if (loud) {
            quiet = 0
            if (speaking == null) speaking = "item${server.items.incrementAndGet()}".also(realtime::started)
            return
        }
        quiet += pcm.size
        val item = speaking ?: return
        if (quiet < PAUSE) return
        speaking = null
        realtime.stopped(item)
        realtime.transcribed(item, server.transcripts.poll().orEmpty())
    }

    private fun id() = "r${server.items.incrementAndGet()}-${++responses}"

    private fun say(text: String, millis: Int, metadata: Pair<String, String>?): String {
        val id = id()
        realtime.created(id, metadata)
        realtime.speak(id, text, millis)
        realtime.done(id)
        return id
    }

    private var plan: Plan? = null

    private fun answer(item: String) {
        val next = server.plans.poll() ?: return run { server.problems += "no plan for $item" }
        plan = next
        val id = id()
        realtime.created(id, "input_item_id" to item)
        realtime.speak(id, next.say, next.millis)
        next.request?.let { realtime.delegate(id, "call-$id", it) }
        realtime.done(id)
    }

    private fun after(callId: String) {
        say(plan?.after ?: "secret result spoken", 100, "call_id" to callId)
    }
}

/** A whole Open WebUI: the session, the chats of [FakeWebUi] and the calls. */
class FakeServer(private val clock: TestClock) : Dispatcher() {
    val web = FakeWebUi()
    val calls = CopyOnWriteArrayList<FakeCall>()
    val plans = ConcurrentLinkedQueue<Plan>()
    val transcripts = ConcurrentLinkedQueue<String>()
    /** What the voice says when it announces a state. */
    val status = "secret announcement"
    val problems = CopyOnWriteArrayList<String>()
    val items = AtomicLong()
    /** The attempts to follow the signals that gave a valid token. */
    val followed = AtomicLong()
    val tokens = CopyOnWriteArrayList<Pair<String, Long>>()

    fun issue(lifetime: Long = 900): Pair<String, Long> =
        ("secret-token-${tokens.size}" to clock.instant().epochSecond + lifetime).also(tokens::add)

    private fun valid(token: String?) = tokens.any { it.first == token && it.second > clock.instant().epochSecond }

    override fun dispatch(request: RecordedRequest): MockResponse {
        val path = request.url.encodedPath
        if (path == "/api/v1/audio/realtime") {
            val call = FakeCall(this)
            calls += call
            return MockResponse.Builder().webSocketUpgrade(Watched(call)).build()
        }
        if (path == "/api/v1/auths/sessions/refresh") {
            val (token, expires) = issue()
            return reply(
                """{"session_id":"s","token":"$token","expires_at":$expires,"refresh_token":"secret-refresh-${tokens.size}"}""",
            )
        }
        if (path == "/ws/socket.io/") return MockResponse.Builder().webSocketUpgrade(Signals()).build()
        if (!valid(request.headers["Authorization"]?.removePrefix("Bearer "))) {
            problems += "bad token on $path"
            return reply("{}", 401)
        }
        return web.dispatch(request).also { if (it.code != 200) problems += "${it.code} on ${request.method} $path" }
    }

    /** The signals are not played here: only the token that the relay gives is looked at. */
    private inner class Signals : okhttp3.WebSocketListener() {
        override fun onOpen(webSocket: okhttp3.WebSocket, response: okhttp3.Response) {
            webSocket.send("""0{"pingInterval":25000,"pingTimeout":20000}""")
        }

        override fun onMessage(webSocket: okhttp3.WebSocket, text: String) {
            if (!text.startsWith("40")) return
            if (tokens.any { "\"${it.first}\"" in text && it.second > clock.instant().epochSecond }) {
                followed.incrementAndGet()
            } else {
                problems += "bad token on the signals"
            }
        }

        override fun onClosing(webSocket: okhttp3.WebSocket, code: Int, reason: String) {
            webSocket.close(1000, null)
        }
    }

    /** Passes everything to the socket of the call, and notes its end and a token that has expired. */
    private inner class Watched(private val call: FakeCall) : okhttp3.WebSocketListener() {
        override fun onMessage(webSocket: okhttp3.WebSocket, text: String) {
            val first = call.socket.auth == null
            call.socket.onMessage(webSocket, text)
            if (first && !valid(call.socket.auth!!.value("token"))) problems += "bad token on a call"
        }

        override fun onClosing(webSocket: okhttp3.WebSocket, code: Int, reason: String) {
            call.closed = true
            call.socket.onClosing(webSocket, code, reason)
        }

        override fun onFailure(webSocket: okhttp3.WebSocket, t: Throwable, response: okhttp3.Response?) {
            call.closed = true
        }
    }
}
