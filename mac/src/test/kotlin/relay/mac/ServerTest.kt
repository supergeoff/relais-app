package relay.mac

import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.net.URI
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import org.java_websocket.client.WebSocketClient
import org.java_websocket.handshake.ServerHandshake
import relay.link.FromPhone
import relay.link.Message
import relay.link.ToPhone

private class Recorded : PhoneLink {
    val events = CopyOnWriteArrayList<String>()
    var onConnected: () -> Unit = {}

    override fun connected(sessionId: String): Liaison {
        events += "connected $sessionId"
        onConnected()
        return object : Liaison {
            override fun lost() {
                events += "lost"
            }
            override fun receive(message: ToPhone) {
                events += "$message"
            }
            override fun audio(turn: Int, pcm16k: ByteArray) {
                events += "audio $turn ${pcm16k.joinToString(",")}"
            }
        }
    }
}

private const val ORIGIN = "http://127.0.0.1:8765"

private class Page(port: Int, path: String = "/badge", headers: Map<String, String> = mapOf("Origin" to ORIGIN)) :
    WebSocketClient(URI("ws://127.0.0.1:$port$path"), headers) {
    val received = LinkedBlockingQueue<String>()
    val closedWith = LinkedBlockingQueue<Int>()
    override fun onOpen(handshake: ServerHandshake) {}
    override fun onMessage(message: String) {
        received += message
    }
    override fun onClose(code: Int, reason: String, remote: Boolean) {
        closedWith += code
    }
    override fun onError(error: Exception) {}
    fun next(): String = received.poll(5, TimeUnit.SECONDS) ?: error("nothing received")
    fun code(): Int = closedWith.poll(5, TimeUnit.SECONDS) ?: error("still open")
    fun hello(session: String = "a", version: Int = 1) = send("""{"type":"hello","version":$version,"session":"$session"}""")
}

/** A page written by hand, to send what a library would not, and to stay silent. */
private class Raw(port: Int, host: String = "127.0.0.1:$port", origin: String? = ORIGIN) : AutoCloseable {
    val socket = Socket()
    val input: InputStream
    val status: String

    init {
        socket.receiveBufferSize = 4096
        socket.connect(InetSocketAddress("127.0.0.1", port))
        socket.soTimeout = 8000
        val request = "GET /badge HTTP/1.1\r\nHost: $host\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
            "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\nSec-WebSocket-Version: 13\r\n" +
            (origin?.let { "Origin: $it\r\n" } ?: "") + "\r\n"
        socket.getOutputStream().write(request.toByteArray())
        input = socket.getInputStream()
        val head = StringBuilder()
        while (!head.endsWith("\r\n\r\n")) {
            val byte = input.read()
            if (byte < 0) break
            head.append(byte.toChar())
        }
        status = head.lineSequence().first()
    }

    fun text(text: String) {
        val bytes = text.toByteArray()
        require(bytes.size < 126)
        // A zero mask leaves the bytes as they are.
        socket.getOutputStream().write(byteArrayOf(0x81.toByte(), (0x80 or bytes.size).toByte(), 0, 0, 0, 0) + bytes)
    }

    /** True when the server ends the connection; what it sends before is read and dropped. */
    fun ended(): Boolean = try {
        val buffer = ByteArray(65_536)
        while (input.read(buffer) >= 0) continue
        true
    } catch (_: java.net.SocketTimeoutException) {
        false
    } catch (_: java.io.IOException) {
        true
    }

    override fun close() = socket.close()
}

private fun frame(turn: Int, pcm: ByteArray): ByteArray =
    ByteBuffer.allocate(4 + pcm.size).order(ByteOrder.LITTLE_ENDIAN).putInt(turn).put(pcm).array()

private fun greeted(state: Any?) = state is Server.State && state.greeted

private fun until(condition: () -> Boolean) {
    val end = System.nanoTime() + 5_000_000_000
    while (!condition()) {
        check(System.nanoTime() < end) { "never happened" }
        Thread.sleep(5)
    }
}

class ServerTest {
    private val phone = Recorded()
    private val pages = mutableListOf<AutoCloseable>()
    private val servers = mutableListOf<Server>()
    private val server = serve()

    private fun serve(helloMillis: Long = 5_000, pingSeconds: Int = 10) =
        Server(0, phone, helloMillis = helloMillis, pingSeconds = pingSeconds).also {
            it.start()
            servers += it
        }

    @AfterTest
    fun stop() {
        pages.forEach { it.close() }
        servers.forEach { it.stop() }
    }

    private fun page(port: Int = server.port, path: String = "/badge", headers: Map<String, String> = mapOf("Origin" to ORIGIN)) =
        Page(port, path, headers).also {
            pages += AutoCloseable { it.close() }
            it.connectBlocking(5, TimeUnit.SECONDS)
        }

    private fun linked(session: String = "a") = page().also {
        it.hello(session)
        assertEquals("""{"type":"hello","version":1}""", it.next())
    }

    @Test
    fun onlyThisMachineIsListenedTo() {
        val other = NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList() }.firstOrNull { it is java.net.Inet4Address } ?: return
        assertFailsWith<java.io.IOException> {
            Socket().use { it.connect(InetSocketAddress(other as InetAddress, server.port), 1000) }
        }
    }

    @Test
    fun onlyTheSimulatorPageIsAccepted() {
        for (headers in listOf(
            emptyMap(),
            mapOf("Origin" to "http://evil.example"),
            mapOf("Origin" to "http://localhost:8765"),
            mapOf("Origin" to "$ORIGIN.evil.example"),
            mapOf("Origin" to "null"),
        )) {
            val refused = page(headers = headers)
            assertTrue(!refused.isOpen, "$headers")
        }
        assertTrue(!page(path = "/badge/x").isOpen)
        assertTrue(!page(path = "/badge?a=1").isOpen)
        assertTrue(!page(path = "/").isOpen)
        assertTrue("101" !in Raw(server.port, host = "evil.example:${server.port}").also(pages::add).status)
        assertTrue("101" !in Raw(server.port, host = "localhost:${server.port}").also(pages::add).status)
        assertTrue("101" !in Raw(server.port, origin = null).also(pages::add).status)
        assertTrue("101" in Raw(server.port).also(pages::add).status)
        assertEquals(emptyList(), phone.events)
    }

    @Test
    fun nothingCountsBeforeAValidHelloAndTheAnswerComesFirst() {
        val page = page()
        page.send("""{"type":"start","turn":1}""")
        page.send(frame(1, byteArrayOf(1, 2)))
        phone.onConnected = { server.send(FromPhone.Link(true)) }
        page.hello()
        assertEquals("""{"type":"hello","version":1}""", page.next())
        assertEquals("""{"type":"link","on":true}""", page.next())
        page.hello("b")
        page.send("not json")
        page.send("""{"type":"start","turn":2}""")
        page.send(frame(2, byteArrayOf(1, 2, 3, 4)))
        until { phone.events.size == 3 }
        assertEquals(listOf("connected a", "Start(turn=2)", "audio 2 1,2,3,4"), phone.events)
    }

    @Test
    fun anotherVersionIsClosed() {
        val page = page()
        page.hello(version = 2)
        assertEquals(4001, page.code())
        assertEquals(emptyList(), phone.events)
    }

    @Test
    fun aPageWithoutHelloIsClosed() {
        val silent = serve(helloMillis = 200)
        assertTrue(page(silent.port).closedWith.poll(5, TimeUnit.SECONDS) != null)
    }

    @Test
    fun aMessageTooLongOrAVoiceTooShortIsRefused() {
        val long = linked()
        long.send("""{"type":"select","id":"${"x".repeat(70_000)}"}""")
        assertEquals(1009, long.code())
        val loud = linked()
        loud.send(frame(1, ByteArray(32_002)))
        assertEquals(1009, loud.code())
        for (bytes in listOf(ByteArray(3), ByteArray(4), ByteArray(7))) {
            val short = linked()
            short.send(bytes)
            assertEquals(1003, short.code())
        }
        val fine = linked()
        fine.send(frame(1, ByteArray(32_000)))
        until { phone.events.last().startsWith("audio 1 ") }
    }

    @Test
    fun aNewPageReplacesTheOldOneWhichIsHeardNoMore() {
        val old = Raw(server.port).also(pages::add)
        old.text("""{"type":"hello","version":1,"session":"a"}""")
        until { phone.events.size == 1 }
        val replaced = server.connections.single()
        val new = linked("b")
        // What the server had already received from the old page, handed to it after the replacement.
        server.text(replaced, """{"type":"start","turn":9}""")
        server.voice(replaced, ByteBuffer.wrap(frame(9, byteArrayOf(1, 2))))
        // The old page has not answered the closing: its frames still arrive.
        old.text("""{"type":"start","turn":9}""")
        Thread.sleep(200)
        new.send("""{"type":"mute","turn":1}""")
        until { "Mute(turn=1)" in phone.events }
        assertEquals(listOf("connected a", "connected b", "Mute(turn=1)"), phone.events)
    }

    @Test
    fun aReplacedPageReceives4002() {
        val old = linked()
        linked("b")
        assertEquals(4002, old.code())
        assertEquals(listOf("connected a", "connected b"), phone.events)
    }

    @Test
    fun theSameSessionComesBackAfterALoss() {
        linked("a").closeBlocking()
        until { phone.events.last() == "lost" }
        linked("a")
        assertEquals(listOf("connected a", "lost", "connected a"), phone.events)
    }

    @Test
    fun aNewPageGetsNothingOfTheOldOneBeforeItsLink() {
        phone.onConnected = {
            server.send(FromPhone.Messages(listOf(Message(true, "old"))))
            server.send(FromPhone.Link(true))
        }
        val page = linked()
        assertEquals("""{"type":"link","on":true}""", page.next())
    }

    @Test
    fun aPageThatDoesNotFollowIsClosed() {
        val slow = Raw(server.port).also(pages::add)
        slow.text("""{"type":"hello","version":1,"session":"a"}""")
        until { phone.events.size == 1 }
        server.send(FromPhone.Link(true))
        val big = FromPhone.Messages(List(6) { Message(true, "x".repeat(1_200)) })
        val start = System.nanoTime()
        repeat(2_000) { server.send(big) }
        assertTrue((System.nanoTime() - start) < 5_000_000_000, "the phone was held")
        until { phone.events.last() == "lost" }
    }

    @Test
    fun aDeadPageIsFound() {
        val quick = serve(pingSeconds = 1)
        val dead = Raw(quick.port).also(pages::add)
        dead.text("""{"type":"hello","version":1,"session":"a"}""")
        // It never answers the pings.
        until { "lost" in phone.events }
    }

    private fun Raw.hello(session: String) = text("""{"type":"hello","version":1,"session":"$session"}""")

    @Test
    fun aPageThatLeavesWhileAnotherArrivesBlocksNothing() {
        // Apart from the others: a server that is blocked cannot be stopped.
        val racing = Server(0, phone)
        racing.start()
        val end = System.nanoTime() + 6_000_000_000
        var round = 0
        while (round < 150 && System.nanoTime() < end) {
            round++
            val old = Raw(racing.port).also(pages::add)
            old.hello("old$round")
            assertTrue(old.input.read() >= 0)
            val new = Raw(racing.port).also(pages::add)
            new.socket.soTimeout = 2_000
            val leaving = Thread { old.close() }
            leaving.start()
            new.hello("new$round")
            val answered = runCatching { new.input.read() >= 0 }.getOrDefault(false)
            assertTrue(answered, "blocked at round $round")
            leaving.join()
            until { "connected new$round" in phone.events }
            new.close()
        }
        racing.stop()
    }

    @Test
    fun aHelloThatCannotBeAnsweredChangesNothing() {
        val old = linked("a")
        val silent = Raw(server.port).also(pages::add)
        until { server.connections.size == 2 }
        val gone = server.connections.last { it.getAttachment<Any?>().let { state -> !greeted(state) } }
        silent.close()
        until { server.connections.size == 1 }
        server.text(gone, """{"type":"hello","version":1,"session":"b"}""")
        server.send(FromPhone.Link(true))
        assertEquals("""{"type":"link","on":true}""", old.next())
        assertEquals(listOf("connected a"), phone.events)
    }

    @Test
    fun aPageThatLeavesRightAfterItsHelloIsSaidLost() {
        repeat(20) { round ->
            val page = Raw(server.port).also(pages::add)
            page.hello("p$round")
            page.close()
        }
        Thread.sleep(500)
        val connected = phone.events.count { it.startsWith("connected") }
        // The pages replaced by the next one are not said lost: the last one is.
        if (connected > 0) assertEquals("lost", phone.events.last())
    }

    @Test
    fun aServerThatFailsAfterItsStartIsSaid() {
        val failures = CopyOnWriteArrayList<String>()
        val broken = Server(0, phone, onBroken = { failures += it.javaClass.simpleName })
        broken.start()
        servers += broken
        broken.failed(java.io.IOException("secret"))
        assertEquals(listOf("IOException"), failures)
    }

    @Test
    fun aPortAlreadyTakenIsSaid() {
        assertFailsWith<java.net.BindException> { Server(server.port, phone).start() }
        assertContentEquals(emptyList<String>().toTypedArray(), phone.events.toTypedArray())
    }
}
