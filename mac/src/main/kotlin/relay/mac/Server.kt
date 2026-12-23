package relay.mac

import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.java_websocket.WebSocket
import org.java_websocket.WebSocketImpl
import org.java_websocket.drafts.Draft
import org.java_websocket.drafts.Draft_6455
import org.java_websocket.exceptions.InvalidDataException
import org.java_websocket.exceptions.WebsocketNotConnectedException
import org.java_websocket.framing.CloseFrame
import org.java_websocket.handshake.ClientHandshake
import org.java_websocket.handshake.ServerHandshakeBuilder
import org.java_websocket.server.WebSocketServer
import relay.link.FromPhone
import relay.link.ToPhone
import relay.link.decode
import relay.link.encode

/** The page of the simulator, the only one accepted. */
internal const val PAGE_ORIGIN = "http://127.0.0.1:8765"

private const val VERSION = 1
private const val OTHER_VERSION = 4001
private const val REPLACED = 4002
private const val MAX_TEXT = 64 * 1024
/** The turn on 4 bytes, then at most 1 s of PCM 16 bit mono at 16 kHz. */
private const val MAX_VOICE = 4 + 32_000
/**
 * The library sometimes forgets a message that is queued while it empties the queue: it would wait for the
 * next one. What waits is asked for again.
 */
private const val FLUSH_MILLIS = 50L
/** Messages that wait for a page that does not read. */
private const val MAX_WAITING = 256

/**
 * The link with the page, on this machine alone. One page at a time: the last one that says `hello`.
 * A replaced page is not heard any more, even for what it sent before.
 *
 * A socket is never closed nor written to under the lock of the server: the library calls `onClose` while
 * it holds the lock of the socket.
 */
class Server(
    private val wanted: Int,
    private val phone: PhoneLink,
    private val journal: Journal = Journal(java.time.Clock.systemUTC()) {},
    private val helloMillis: Long = 5_000,
    private val pingSeconds: Int = 10,
    private val onBroken: (Exception) -> Unit = {},
) {
    internal class State {
        @Volatile var greeted = false
        var gone = false
    }

    /** At the start, the port is taken; later, the server is of no more use. */
    internal fun failed(failure: Exception) {
        if (!started.completeExceptionally(failure)) onBroken(failure)
    }

    private class Page(val socket: WebSocket) {
        lateinit var liaison: Liaison

        /** Nothing leaves before the `link` of the phone: what it queued for an earlier page is dropped. */
        var linked = false
    }

    private val started = CompletableFuture<Unit>()
    private val timer = Executors.newSingleThreadScheduledExecutor { Thread(it, "hello").apply { isDaemon = true } }
    private var page: Page? = null

    private val socket = object : WebSocketServer(
        InetSocketAddress("127.0.0.1", wanted),
        1,
        listOf<Draft>(Draft_6455(emptyList(), MAX_TEXT)),
    ) {
        /** Refused during the handshake: nothing of another page is ever read. */
        override fun onWebsocketHandshakeReceivedAsServer(
            conn: WebSocket,
            draft: Draft,
            request: ClientHandshake,
        ): ServerHandshakeBuilder {
            val accepted = request.resourceDescriptor == "/badge" &&
                request.getFieldValue("Origin") == PAGE_ORIGIN &&
                request.getFieldValue("Host") == "127.0.0.1:$port"
            if (!accepted) throw InvalidDataException(CloseFrame.POLICY_VALIDATION, "refused")
            return super.onWebsocketHandshakeReceivedAsServer(conn, draft, request)
        }

        override fun onOpen(conn: WebSocket, handshake: ClientHandshake) {
            val state = State()
            conn.setAttachment(state)
            timer.schedule({ if (!state.greeted) conn.close(CloseFrame.POLICY_VALIDATION) }, helloMillis, TimeUnit.MILLISECONDS)
        }

        override fun onMessage(conn: WebSocket, message: String) = text(conn, message)

        override fun onMessage(conn: WebSocket, message: ByteBuffer) = voice(conn, message)

        override fun onClose(conn: WebSocket, code: Int, reason: String?, remote: Boolean) = closed(conn)

        override fun onError(conn: WebSocket?, ex: Exception) {
            // Without a connection, the server itself failed.
            if (conn == null) failed(ex)
        }

        override fun onStart() {
            started.complete(Unit)
        }
    }

    val port: Int get() = socket.port

    internal val connections: Collection<WebSocket> get() = socket.connections

    /** Returns once the port is listened to; throws `BindException` when it is taken. */
    fun start() {
        socket.isReuseAddr = true
        socket.connectionLostTimeout = pingSeconds
        socket.start()
        try {
            started.get(10, TimeUnit.SECONDS)
        } catch (failure: ExecutionException) {
            stop()
            throw failure.cause!!
        }
        timer.scheduleWithFixedDelay(::flush, FLUSH_MILLIS, FLUSH_MILLIS, TimeUnit.MILLISECONDS)
    }

    private fun flush() {
        // An exception would end the timer.
        socket.connections.filter { it.hasBufferedData() }.forEach { runCatching { socket.onWriteDemand(it) } }
    }

    internal fun text(conn: WebSocket, message: String) {
        val state = conn.getAttachment<State>() ?: return
        val decoded = decode(message)
        if (state.greeted) {
            synchronized(this) {
                val current = page?.takeIf { it.socket === conn } ?: return
                if (decoded == null || decoded is ToPhone.Hello) return
                journal.received(decoded)
                current.liaison.receive(decoded)
            }
            return
        }
        if (decoded !is ToPhone.Hello) return
        state.greeted = true
        if (decoded.version != VERSION) return conn.close(OTHER_VERSION)
        // The new page is answered before the old one is left: a page already gone changes nothing.
        try {
            conn.send(encode(FromPhone.Hello(VERSION)))
        } catch (_: WebsocketNotConnectedException) {
            return
        }
        val replaced = synchronized(this) {
            val old = page
            journal.page()
            // In place before the phone answers.
            val new = Page(conn).also { page = it }
            new.liaison = phone.connected(decoded.session)
            // Its closing may have come before it was in place.
            if (state.gone) leave(new)
            old
        }
        replaced?.socket?.close(REPLACED)
    }

    internal fun voice(conn: WebSocket, message: ByteBuffer) {
        val size = message.remaining()
        val refusal = synchronized(this) {
            val current = page?.takeIf { it.socket === conn } ?: return
            // The turn and at least one whole sample.
            when {
                size > MAX_VOICE -> CloseFrame.TOOBIG
                size < 6 || size % 2 != 0 -> CloseFrame.REFUSE
                else -> {
                    val turn = message.order(ByteOrder.LITTLE_ENDIAN).getInt()
                    val pcm = ByteArray(message.remaining()).also(message::get)
                    journal.audio(turn, pcm.size)
                    current.liaison.audio(turn, pcm)
                    null
                }
            }
        }
        refusal?.let(conn::close)
    }

    @Synchronized
    private fun closed(conn: WebSocket) {
        conn.getAttachment<State>()?.gone = true
        page?.takeIf { it.socket === conn }?.let(::leave)
    }

    private fun leave(current: Page) {
        page = null
        current.liaison.lost()
    }

    /** Never waits: a page that does not follow is cut. */
    fun send(message: FromPhone) {
        val current = synchronized(this) {
            val current = page ?: return
            if (message is FromPhone.Link) current.linked = true
            if (!current.linked) return
            journal.sent(message)
            current
        }
        try {
            current.socket.send(encode(message))
        } catch (_: WebsocketNotConnectedException) {
            return
        }
        // A closing frame would wait behind the others: the connection is cut.
        if ((current.socket as WebSocketImpl).outQueue.size > MAX_WAITING) {
            current.socket.closeConnection(CloseFrame.POLICY_VALIDATION, "too slow")
        }
    }

    fun stop() {
        timer.shutdownNow()
        socket.stop(1_000)
    }
}
