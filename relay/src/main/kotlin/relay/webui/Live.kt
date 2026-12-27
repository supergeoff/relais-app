package relay.webui

import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import relay.account.ServerError
import relay.account.ServerUnreachable
import relay.account.Session
import relay.account.forCredentials
import relay.account.string

/** What happened to a conversation. */
enum class Change { BLOCKED, FINISHED, FAILED, OUTPUT, READ }

sealed interface LiveEvent {
    /** The account is joined: what happened before is to be read again. */
    data object Joined : LiveEvent
    data object Lost : LiveEvent

    /** The same [Change.FINISHED] may come several times: the conversation is read again. */
    data class Changed(val chatId: String, val messageId: String?, val change: Change) : LiveEvent
}

/** Waits between two attempts; the last one is repeated. */
private val RETRY = listOf(1, 2, 5, 15, 30, 60).map { it.seconds }

/** How long a server may say nothing before it has announced its own delays. */
private val OPENING = 45.seconds

private val REJOIN = 60.seconds

/** A connection and when it was last heard, in [Live]'s ticks. */
private class Link(val frames: Channel<String>, @Volatile var heardAt: Long) {
    @Volatile
    var silence = OPENING
}

/** A wait before the next attempt, over at [at] in [Live]'s ticks even if the delay was stopped. */
private class Retry(val at: Long) {
    val hurry = Channel<Unit>(Channel.CONFLATED)
}

/**
 * The part of socket.io that the server's signals need, over one WebSocket. It never sends `heartbeat`,
 * which would mark the account as active. [ticks] is a monotonic time in milliseconds, which goes on while
 * the device sleeps: the delays of the coroutines do not.
 */
class Live(private val session: Session, http: OkHttpClient, private val ticks: () -> Long) {
    private val http = http.forCredentials().newBuilder().callTimeout(java.time.Duration.ZERO).build()

    // A cancelled collection may end after the next one began: each clears only what it set.
    private val link = AtomicReference<Link?>()
    private val retry = AtomicReference<Retry?>()

    /**
     * For a device that wakes up, from any thread: closes a connection that was silent too long, or starts
     * the next attempt when it is due.
     */
    fun check() {
        val link = link.get()
        if (link != null) {
            if (ticks() - link.heardAt >= link.silence.inWholeMilliseconds) link.frames.close()
        } else {
            retry.get()?.let { if (ticks() >= it.at) it.hurry.trySend(Unit) }
        }
    }

    /**
     * Cold. Reconnects until it is cancelled ; throws SessionExpired.
     *
     * [heard] is told each change and each loss on the thread that reads the socket, before the event goes on,
     * so that a device can be kept awake for it. It may be told the same loss twice.
     */
    fun events(heard: (LiveEvent) -> Unit = {}): Flow<LiveEvent> = flow {
        var attempt = 0
        while (true) {
            try {
                // A server that cuts right after each join is waited for longer each time.
                connection(heard, held = { attempt = 0 }) { emit(it) }
            } catch (_: ServerError) {
                // A renewal that fails now may pass later.
            } catch (_: ServerUnreachable) {
            }
            val wait = RETRY[minOf(attempt++, RETRY.lastIndex)]
            val next = Retry(ticks() + wait.inWholeMilliseconds)
            retry.set(next)
            try {
                heard(LiveEvent.Lost)
                emit(LiveEvent.Lost)
                withTimeoutOrNull(wait) { next.hurry.receive() }
            } finally {
                retry.compareAndSet(next, null)
            }
        }
        // The collector runs apart: a slow one does not delay the pings, and its failures are not taken for
        // the network's.
    }.buffer(Channel.UNLIMITED)

    /** One connection, until it is lost, silent or refused. */
    private suspend fun connection(
        heard: (LiveEvent) -> Unit,
        held: () -> Unit,
        deliver: suspend (LiveEvent) -> Unit,
    ): Unit = coroutineScope {
        val frames = Channel<String>(Channel.UNLIMITED)
        val request = Request.Builder().url("${session.server()}/ws/socket.io/?EIO=4&transport=websocket").build()
        val current = Link(frames, ticks())
        val socket = http.newWebSocket(request, listener(current, heard))
        link.set(current)
        var joiner: Job? = null
        // The joins are sent apart: a renewal of the token does not delay the pings.
        val due = Channel<Unit>(Channel.CONFLATED)
        var askedAt = 0L
        fun join() {
            askedAt = ticks()
            due.trySend(Unit)
        }
        var joined = false
        try {
            while (true) {
                val frame = withTimeoutOrNull(current.silence) { frames.receiveCatching().getOrNull() } ?: break
                when {
                    // The server's pings wake a sleeping device: the session is renewed on them.
                    frame == "2" -> {
                        socket.send("3")
                        if (joiner != null && ticks() - askedAt >= REJOIN.inWholeMilliseconds) join()
                    }
                    frame.startsWith("0") -> {
                        current.silence = silenceAllowed(frame) ?: break
                        socket.send("40" + buildJsonObject { put("token", token()) })
                    }
                    frame.startsWith("40") -> if (joiner == null) {
                        joiner = launch { sendJoins(socket, due) }
                        join()
                    }
                    frame.startsWith("41") || frame.startsWith("44") -> break
                    frame.startsWith("43") -> when (accepted(frame)) {
                        false -> break
                        true -> if (!joined) {
                            joined = true
                            heard(LiveEvent.Joined)
                            deliver(LiveEvent.Joined)
                        } else {
                            // The link lasted until the next join.
                            held()
                        }
                        null -> {}
                    }
                    frame.startsWith("42") -> changed(frame)?.let { deliver(it) }
                }
            }
        } finally {
            link.compareAndSet(current, null)
            joiner?.cancel()
            socket.cancel()
        }
    }

    private suspend fun token() = session.token(2.minutes)

    /** The server forgets a connection that does not join again. */
    private suspend fun sendJoins(socket: WebSocket, due: Channel<Unit>) {
        var id = 0
        for (unused in due) {
            val message = buildJsonArray {
                add("user-join")
                val token = token()
                addJsonObject { putJsonObject("auth") { put("token", token) } }
            }
            socket.send("42${id++}$message")
        }
    }

    private fun listener(link: Link, heard: (LiveEvent) -> Unit) = object : WebSocketListener() {
        override fun onMessage(webSocket: WebSocket, text: String) {
            link.heardAt = ticks()
            if (current() && text.startsWith("42")) changed(text)?.let(heard)
            link.frames.trySend(text)
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(1000, null)
            lost()
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = lost()

        /** A socket that was given up says nothing more. */
        private fun current() = this@Live.link.get() === link

        private fun lost() {
            if (current()) heard(LiveEvent.Lost)
            link.frames.close()
        }
    }
}

private fun parse(text: String) = runCatching { Json.parseToJsonElement(text) }.getOrNull()

/** The array after the packet type and its acknowledgement number. */
private fun arguments(frame: String): JsonArray? = parse(frame.drop(2).dropWhile(Char::isDigit)) as? JsonArray

private fun silenceAllowed(open: String) = runCatching {
    val delays = parse(open.drop(1)) as JsonObject
    (delays.number("pingInterval") + delays.number("pingTimeout")).milliseconds
}.getOrNull()

private fun JsonObject.number(name: String) = getValue(name).jsonPrimitive.content.toLong()

/** Whether the server answered a join with the account. Null when the answer cannot be read. */
private fun accepted(frame: String): Boolean? = arguments(frame)?.let { it.firstOrNull() is JsonObject }

private fun JsonObject.child(name: String) = get(name) as? JsonObject

private fun JsonObject.flag(name: String) = runCatching { get(name)?.jsonPrimitive?.booleanOrNull }.getOrNull()

private fun changed(frame: String): LiveEvent.Changed? {
    val arguments = arguments(frame) ?: return null
    if (arguments.size < 2 || runCatching { arguments[0].jsonPrimitive.content }.getOrNull() != "events") return null
    val event = arguments[1] as? JsonObject ?: return null
    // The server marks what its own pages must not show.
    if (event.flag("internal") == true || event.flag("shared") == true) return null
    val data = event.child("data") ?: return null
    val inner = data.child("data")
    val type = data.string("type")
    val listed = if (type == "chat:list") inner?.string("chat_id") else null
    val chatId = listed ?: event.string("chat_id") ?: return null
    val change = when (type) {
        "chat:active" -> when {
            inner?.flag("pending_approval") == true -> Change.BLOCKED
            inner?.flag("active") == false -> Change.FINISHED
            else -> null
        }
        "chat:completion" -> when {
            inner?.flag("done") == true -> Change.FINISHED
            inner != null && "output" in inner -> Change.OUTPUT
            else -> null
        }
        // The server says the same when a page only opens the chat.
        "chat:list" -> if (inner != null && "last_read_at" in inner) Change.READ else Change.FINISHED
        "chat:message:error" -> Change.FAILED
        else -> null
    } ?: return null
    return LiveEvent.Changed(chatId, event.string("message_id"), change)
}
