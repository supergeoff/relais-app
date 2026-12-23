package relay.call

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
            assertEquals(302, assertFailsWith<BridgeFailed> { SocketBridge(OkHttpClient()).open(auth) }.code)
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
}
