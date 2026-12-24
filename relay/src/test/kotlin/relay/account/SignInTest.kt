package relay.account

import java.io.IOException
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.util.Base64
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockWebServer
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request

class SignInTest {
    private val server = MockWebServer()
    private val clock = FakeClock()
    private val http = OkHttpClient()
    private val signIn = SignIn(http, clock)

    // The server calls itself "localhost", which is refused without HTTPS.
    private fun address(path: String) = "http://127.0.0.1:${server.port}$path"

    @BeforeTest
    fun start() = server.start()

    @AfterTest
    fun stop() = server.close()

    private fun browse(url: String): Pair<Int, String> =
        http.newCall(Request.Builder().url(url).build()).execute().use { it.code to it.body.string() }

    private fun begin(): Attempt {
        server.enqueue(reply("""{"session_id":"$SESSION_ID"}"""))
        return runBlocking { signIn.begin(address("/webui/"), "Relais du badge", "dans le Terminal") }
    }

    @Test
    fun theCodeIsExchangedWithAMatchingPkcePair() {
        val attempt = begin()
        val asked = server.takeRequest()
        assertEquals("/webui/api/v1/auths/sessions/requests", asked.url.encodedPath)
        assertEquals("Relais du badge", asked.field("name"))
        assertEquals(address("/webui/auth/sessions/$SESSION_ID"), attempt.url)
        val redirect = asked.field("redirect_uri")
        val state = asked.field("state")
        assertTrue(state.length in 32..256)
        assertEquals("127.0.0.1", redirect.toHttpUrl().host)
        assertEquals("/callback", redirect.toHttpUrl().encodedPath)

        server.enqueue(credentials("access-1", "refresh-1", 1_000_900))
        runBlocking {
            val result = async(Dispatchers.Default) { attempt.await {} }
            assertEquals(400, browse(redirect.replace("/callback", "/favicon.ico")).first)
            assertEquals(400, browse("$redirect?code=stolen&state=wrong").first)
            val (status, page) = browse("$redirect?code=the-code&state=$state")
            assertEquals(200, status)
            assertTrue("Terminal" in page)
            assertFalse("<script" in page)
            val stored = result.await()
            assertEquals("access-1", stored.accessToken)
            assertEquals("refresh-1", stored.refreshToken)
            assertEquals(SESSION_ID, stored.sessionId)
            assertEquals(address("/webui"), stored.server)
        }
        val exchange = server.takeRequest()
        assertEquals("/webui/api/v1/auths/sessions/exchange", exchange.url.encodedPath)
        assertEquals("the-code", exchange.field("code"))
        assertEquals(SESSION_ID, exchange.field("session_id"))
        assertEquals(redirect, exchange.field("redirect_uri"))
        val digest = MessageDigest.getInstance("SHA-256").digest(exchange.field("code_verifier").toByteArray())
        assertEquals(asked.field("code_challenge"), Base64.getUrlEncoder().withoutPadding().encodeToString(digest))
        listOf("Origin", "Referer", "Cookie", "Sec-Fetch-Site", "Sec-Fetch-Mode").forEach {
            assertNull(exchange.headers[it], it)
        }
        assertEquals(2, server.requestCount)
    }

    private fun failureAfter(callback: String): SignInFailed {
        val attempt = begin()
        val asked = server.takeRequest()
        return runBlocking {
            val result = async(Dispatchers.Default) { runCatching { attempt.await {} } }
            val (_, page) = browse("${asked.field("redirect_uri")}?$callback&state=${asked.field("state")}")
            assertTrue("La connexion a échoué. La suite se passe dans le Terminal." in page)
            result.await().exceptionOrNull() as SignInFailed
        }
    }

    @Test
    fun theLastPageSaysWhereToGoBack() {
        server.enqueue(reply("""{"session_id":"$SESSION_ID"}"""))
        val attempt = runBlocking { signIn.begin(address("/"), "x", "dans RELAIS") }
        val asked = server.takeRequest()
        server.enqueue(credentials("access-1", "refresh-1", 1_000_900))
        runBlocking {
            val result = async(Dispatchers.Default) { attempt.await {} }
            val (_, page) = browse("${asked.field("redirect_uri")}?code=c&state=${asked.field("state")}")
            assertTrue("Cet onglet peut être fermé. La suite se passe dans RELAIS." in page)
            result.await()
        }
    }

    @Test
    fun aCallbackWithoutCodeIsARefusal() {
        assertEquals(SignInFailed.Reason.REFUSED, failureAfter("error=access_denied").reason)
    }

    @Test
    fun aRejectedExchangeIsARefusal() {
        server.enqueue(reply("""{"session_id":"$SESSION_ID"}"""))
        val attempt = runBlocking { signIn.begin(address("/"), "x", "dans le Terminal") }
        val asked = server.takeRequest()
        server.enqueue(reply("secret-body", 401))
        val failure = runBlocking {
            val result = async(Dispatchers.Default) { runCatching { attempt.await {} } }
            browse("${asked.field("redirect_uri")}?code=c&state=${asked.field("state")}")
            result.await().exceptionOrNull()!!
        }
        assertEquals(SignInFailed.Reason.REFUSED, (failure as SignInFailed).reason)
        assertFalse("secret-body" in failure.stackTraceToString())
    }

    @Test
    fun theCallbackIsAwaitedTenMinutesAtMost() {
        val attempt = begin()
        clock.now = clock.now.plusSeconds(601)
        val failure = assertFailsWith<SignInFailed> { runBlocking { attempt.await {} } }
        assertEquals(SignInFailed.Reason.TIMED_OUT, failure.reason)
    }

    @Test
    fun aClientThatTricklesItsRequestIsDroppedAfterTwoSeconds() {
        val attempt = begin()
        val port = server.takeRequest().field("redirect_uri").toHttpUrl().port
        runBlocking {
            val result = async(Dispatchers.Default) { runCatching { attempt.await {} } }
            Socket("127.0.0.1", port).use { slow ->
                slow.soTimeout = 250
                val started = System.nanoTime()
                var closed = false
                while (!closed && System.nanoTime() - started < 6_000_000_000) {
                    closed = try {
                        slow.getOutputStream().write('G'.code)
                        slow.getInputStream().read() < 0
                    } catch (_: SocketTimeoutException) {
                        false
                    } catch (_: IOException) {
                        true
                    }
                }
                assertTrue(closed, "still open after 6 seconds")
                assertTrue(System.nanoTime() - started < 4_000_000_000)
            }
            clock.now = clock.now.plusSeconds(601)
            result.await()
        }
    }

    @Test
    fun theWaitGoesOnBeforeTenMinutesAndThenStops() {
        val attempt = begin()
        val redirect = server.takeRequest().field("redirect_uri")
        runBlocking {
            val result = async(Dispatchers.Default) { runCatching { attempt.await {} } }
            clock.now = clock.now.plusSeconds(599)
            // Two answers: the clock is read again between them.
            repeat(2) { assertEquals(400, browse("$redirect?state=wrong").first) }
            assertTrue(result.isActive)
            clock.now = clock.now.plusSeconds(1)
            val failure = result.await().exceptionOrNull() as SignInFailed
            assertEquals(SignInFailed.Reason.TIMED_OUT, failure.reason)
        }
    }

    @Test
    fun onlyHttpsOrTheLoopbackAddressIsAccepted() {
        listOf("http://example.com", "http://localhost:3000", "ftp://x", "https://u:p@example.com", "https://example.com?a=1", "nothing")
            .forEach {
                val failure = assertFailsWith<SignInFailed>(it) { runBlocking { signIn.begin(it, "x", "dans le Terminal") } }
                assertEquals(SignInFailed.Reason.BAD_ADDRESS, failure.reason)
            }
    }

    @Test
    fun aSessionIdThatIsNotAUuidIsRejected() {
        server.enqueue(reply("""{"session_id":"../../x"}"""))
        assertFailsWith<ServerError> { runBlocking { signIn.begin(address("/"), "x", "dans le Terminal") } }
    }
}
