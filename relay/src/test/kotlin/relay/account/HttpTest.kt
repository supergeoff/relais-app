package relay.account

import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlinx.serialization.json.JsonObject
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.SocketEffect
import okhttp3.OkHttpClient
import okhttp3.Request

fun lost(): MockResponse = MockResponse.Builder().onResponseStart(SocketEffect.ShutdownConnection).build()

class HttpTest {
    private val server = MockWebServer()
    private val http = OkHttpClient().forCredentials()

    @BeforeTest
    fun start() = server.start()

    @AfterTest
    fun stop() = server.close()

    private fun get() = Request.Builder().url(server.url("/a")).build()

    @Test
    fun aPostWhoseReplyIsLostIsNotSentAgain() {
        server.enqueue(reply("{}"))
        server.enqueue(lost())
        server.enqueue(reply("{}"))
        http.send(get())
        assertFailsWith<ServerUnreachable> { http.send(post(server.url("/b").toString(), JsonObject(emptyMap()))) }
        assertEquals(2, server.requestCount)
    }

    @Test
    fun theServerHasThirtySecondsToAnswer() {
        assertEquals(30_000, http.readTimeoutMillis)
        assertEquals(30_000, http.callTimeoutMillis)
    }

    @Test
    fun aGetIsSentOnceMore() {
        server.enqueue(lost())
        server.enqueue(reply("ok"))
        assertEquals(200 to "ok", http.send(get()))
        server.enqueue(lost())
        server.enqueue(lost())
        server.enqueue(reply("never"))
        assertFailsWith<ServerUnreachable> { http.send(get()) }
        assertEquals(4, server.requestCount)
    }
}
