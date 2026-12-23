package relay.call

import java.net.InetAddress
import java.net.ServerSocket
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.put
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import relay.account.SessionExpired

class BridgeTest {
    private fun withServer(response: MockResponse, block: suspend (MockWebServer, Auth) -> Unit) {
        MockWebServer().use { server ->
            server.enqueue(response)
            server.start()
            val address = server.url("/").toString().trimEnd('/')
            runBlocking { withTimeout(10_000) { block(server, Auth(address, "secret-token", "model-1")) } }
        }
    }

    @Test
    fun theTokenTravelsInTheFirstMessageOnly() {
        val socket = FakeSocket()
        withServer(socket.response()) { server, auth ->
            val bridge = SocketBridge(OkHttpClient())
            assertEquals(Ready("voice-model", "voice"), bridge.open(auth))
            bridge.send(Command.Ping)
            assertEquals("bridge.pong", bridge.events.first().kind())
            bridge.close()
            val request = server.takeRequest()
            assertEquals("/api/v1/audio/realtime", request.target)
            assertEquals(null, request.headers["Authorization"])
            assertEquals(
                event("auth") {
                    put("token", "secret-token")
                    put("model_id", "model-1")
                },
                socket.auth,
            )
            assertFalse("secret-token" in auth.toString())
        }
    }

    @Test
    fun aRedirectIsNotFollowed() {
        val redirect = MockResponse.Builder().code(302).addHeader("Location", "/elsewhere").build()
        withServer(redirect) { server, auth ->
            val failure = assertFailsWith<BridgeFailed> { SocketBridge(OkHttpClient()).open(auth) }
            assertEquals(302, failure.code)
            assertEquals(Loss.REFUSED, failure.loss)
            assertEquals(1, server.requestCount)
        }
    }

    @Test
    fun aRefusedTokenIsAnExpiredSession() {
        val listener = object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                webSocket.send("""{"type":"bridge.error","message":"Authentication expired or invalid"}""")
            }
        }
        withServer(MockResponse.Builder().webSocketUpgrade(listener).build()) { _, auth ->
            assertFailsWith<SessionExpired> { SocketBridge(OkHttpClient()).open(auth) }
        }
    }

    @Test
    fun aMessageThatIsNotJsonIsAProtocolLoss() {
        assertEquals(Loss.PROTOCOL, lostAfterReady { it.send("not json") }.loss)
    }

    @Test
    fun aServerThatCannotBeReachedIsANetworkLoss() {
        val address = ServerSocket(0).use { "http://127.0.0.1:${it.localPort}" }
        runBlocking {
            val failure = assertFailsWith<BridgeFailed> {
                withTimeout(5_000) { SocketBridge(OkHttpClient()).open(Auth(address, "t", "m")) }
            }
            assertEquals(Loss.NETWORK, failure.loss)
        }
    }

    private fun lostAfterReady(lose: (WebSocket) -> Unit): BridgeFailed {
        val socket = FakeSocket()
        var failure: BridgeFailed? = null
        withServer(socket.response()) { _, auth ->
            val bridge = SocketBridge(OkHttpClient())
            bridge.open(auth)
            lose(socket.socket)
            failure = assertFailsWith<BridgeFailed> { withTimeout(3_000) { bridge.events.collect {} } }
            bridge.close()
        }
        return failure!!
    }

    @Test
    fun aClosingByTheServerEndsTheEventsWithItsCode() {
        val failure = lostAfterReady { it.close(1011, null) }
        assertEquals(1011, failure.code)
        assertEquals(Loss.NETWORK, failure.loss)
    }

    /** MockWebServer cannot cut a WebSocket without a closing frame: this server does it by hand. */
    @Test
    fun aCutConnectionEndsTheEvents() {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            val cut = CountDownLatch(1)
            val serving = thread {
                server.accept().use { client ->
                    val lines = client.getInputStream().bufferedReader()
                    val key = generateSequence { lines.readLine() }.takeWhile { it.isNotEmpty() }
                        .first { it.startsWith("Sec-WebSocket-Key:") }.substringAfter(':').trim()
                    while (lines.ready()) lines.read()
                    val accept = Base64.getEncoder().encodeToString(
                        MessageDigest.getInstance("SHA-1")
                            .digest("${key}258EAFA5-E914-47DA-95CA-C5AB0DC85B11".toByteArray()),
                    )
                    val ready = """{"type":"bridge.ready","model":"m","voice":"v","sample_rate":24000}""".toByteArray()
                    client.getOutputStream().write(
                        (
                            "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
                                "Sec-WebSocket-Accept: $accept\r\n\r\n"
                            ).toByteArray() + byteArrayOf(0x81.toByte(), ready.size.toByte()) + ready,
                    )
                    cut.await(10, TimeUnit.SECONDS)
                }
            }
            runBlocking {
                val bridge = SocketBridge(OkHttpClient())
                withTimeout(5_000) { bridge.open(Auth("http://127.0.0.1:${server.localPort}", "t", "m")) }
                cut.countDown()
                val failure = assertFailsWith<BridgeFailed> { withTimeout(3_000) { bridge.events.collect {} } }
                assertEquals(null, failure.code)
                assertEquals(Loss.NETWORK, failure.loss)
                bridge.close()
            }
            serving.join()
        }
    }
}
