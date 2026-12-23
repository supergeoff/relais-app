package relay.account

import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient

class SessionTest {
    private val server = MockWebServer()
    private val clock = FakeClock()
    private val store = MemoryStore()
    private var offline = false
    private val http = OkHttpClient.Builder()
        .addInterceptor { if (offline) throw IOException("unreachable host.example") else it.proceed(it.request()) }
        .build()
    private val session = Session(store, http, clock)
    private val now = clock.now.epochSecond

    @BeforeTest
    fun start() {
        server.start()
        store.value = Stored(server.url("/webui").toString(), SESSION_ID, "access-1", now + 60, "refresh-1")
    }

    @AfterTest
    fun stop() = server.close()

    private fun token() = runBlocking { session.token(5.minutes) }

    @Test
    fun aTokenValidLongEnoughIsReturnedWithoutRequest() {
        store.value = store.value!!.copy(expiresAt = now + 600)
        assertEquals("access-1", token())
        assertEquals(0, server.requestCount)
    }

    @Test
    fun aLostRenewalIsSentOnceMoreWithTheSameRequestId() {
        server.enqueue(lost())
        server.enqueue(credentials("access-2", "refresh-2", now + 900))
        assertEquals("access-2", token())
        val first = server.takeRequest()
        assertEquals(first.field("request_id"), server.takeRequest().field("request_id"))
        assertEquals(2, server.requestCount)
    }

    @Test
    fun theRequestIdIsStoredBeforeTheRefreshLeaves() {
        var storedAtReceipt: Stored? = null
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                storedAtReceipt = store.value
                return credentials("access-2", "refresh-2", now + 900)
            }
        }
        assertEquals("access-2", token())
        val request = server.takeRequest()
        assertEquals("/webui/api/v1/auths/sessions/refresh", request.url.encodedPath)
        assertEquals("refresh-1", request.field("refresh_token"))
        assertEquals(request.field("request_id"), storedAtReceipt!!.pendingRequestId)
        assertEquals("refresh-1", storedAtReceipt!!.refreshToken)
        assertEquals("refresh-2", store.value!!.refreshToken)
        assertEquals(now + 900, store.value!!.expiresAt)
        assertNull(store.value!!.pendingRequestId)
        assertEquals(9_999_999, store.value!!.refreshExpiresAt)
        listOf("Origin", "Referer", "Cookie", "Sec-Fetch-Site", "Sec-Fetch-Mode").forEach {
            assertNull(request.headers[it], it)
        }
    }

    @Test
    fun afterAStopTheSameTokenAndRequestIdLeaveAgain() {
        server.enqueue(reply("oops", 500))
        server.enqueue(credentials("access-2", "refresh-2", now + 900))
        assertFailsWith<ServerError> { token() }
        val restarted = Session(store, http, clock)
        assertEquals("access-2", runBlocking { restarted.token(5.minutes) })
        val first = server.takeRequest()
        val second = server.takeRequest()
        assertEquals(first.field("refresh_token"), second.field("refresh_token"))
        assertEquals(first.field("request_id"), second.field("request_id"))
    }

    @Test
    fun twoSimultaneousCallsRefreshOnce() {
        server.enqueue(credentials("access-2", "refresh-2", now + 900))
        val tokens = runBlocking {
            val first = async(Dispatchers.Default) { session.token(5.minutes) }
            val second = async(Dispatchers.Default) { session.token(5.minutes) }
            listOf(first.await(), second.await())
        }
        assertEquals(listOf("access-2", "access-2"), tokens)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun a401ClearsTheSession() {
        server.enqueue(reply("""{"detail":"no"}""", 401))
        assertFailsWith<SessionExpired> { token() }
        assertNull(store.value)
    }

    @Test
    fun aNetworkFailureKeepsTheSessionAndHidesTheAddress() {
        offline = true
        val failure = assertFailsWith<ServerUnreachable> { token() }
        assertFalse("host.example" in failure.stackTraceToString())
        assertEquals("refresh-1", store.value!!.refreshToken)
        assertNotNull(store.value!!.pendingRequestId)
    }

    @Test
    fun aRedirectIsNotFollowedAndKeepsTheSession() {
        server.enqueue(MockResponse.Builder().code(307).addHeader("Location", server.url("/other").toString()).build())
        assertEquals(307, assertFailsWith<ServerError> { token() }.status)
        assertEquals(1, server.requestCount)
        assertNotNull(store.value)
    }

    @Test
    fun anUnreadableReplyKeepsTheSessionAndHidesTheBody() {
        server.enqueue(reply("<html>secret-body"))
        val failure = assertFailsWith<ServerError> { token() }
        assertFalse("secret-body" in failure.stackTraceToString())
        assertEquals("refresh-1", store.value!!.refreshToken)
    }

    @Test
    fun cancellationDoesNotLoseTheReply() {
        val received = CountDownLatch(1)
        val release = CountDownLatch(1)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                received.countDown()
                release.await(5, TimeUnit.SECONDS)
                return credentials("access-2", "refresh-2", now + 900)
            }
        }
        runBlocking {
            val job = launch(Dispatchers.Default) { session.token(5.minutes) }
            assertTrue(received.await(5, TimeUnit.SECONDS))
            job.cancel()
            release.countDown()
            job.cancelAndJoin()
        }
        assertEquals("refresh-2", store.value!!.refreshToken)
    }

    @Test
    fun toStringHidesTokensAndAddress() {
        val text = store.value.toString()
        listOf("access-1", "refresh-1", "http", "webui").forEach { assertFalse(it in text, it) }
    }

    @Test
    fun aStoredSessionSurvivesJson() {
        val value = store.value!!.copy(pendingRequestId = "id")
        assertEquals(value, Stored.fromJson(value.toJson()))
        val ending = value.copy(refreshExpiresAt = 9_999_999)
        assertEquals(ending, Stored.fromJson(ending.toJson()))
        // A file written before the field existed.
        assertNull(Stored.fromJson(value.toJson())!!.refreshExpiresAt)
    }

    @Test
    fun accountNameAndVersionComeFromTheApi() {
        store.value = store.value!!.copy(expiresAt = now + 600)
        server.enqueue(reply("""{"name":"Ada"}"""))
        server.enqueue(reply("""{"version":"0.15.0"}"""))
        runBlocking {
            assertEquals("Ada", session.accountName())
            assertEquals("0.15.0", session.serverVersion())
        }
        val account = server.takeRequest()
        assertEquals("/webui/api/v1/auths/", account.url.encodedPath)
        assertEquals("Bearer access-1", account.headers["Authorization"])
        assertEquals("/webui/api/version", server.takeRequest().url.encodedPath)
    }

    @Test
    fun signOutRevokesThenClears() {
        store.value = store.value!!.copy(expiresAt = now + 600)
        server.enqueue(reply("""{"status":true}"""))
        assertTrue(runBlocking { session.signOut() })
        val request = server.takeRequest()
        assertEquals("DELETE", request.method)
        assertEquals("/webui/api/v1/auths/sessions/$SESSION_ID", request.url.encodedPath)
        assertNull(store.value)
    }

    @Test
    fun a401OnTheAccountMeansTheSessionExpired() {
        store.value = store.value!!.copy(expiresAt = now + 600)
        server.enqueue(reply("{}", 401))
        assertFailsWith<SessionExpired> { runBlocking { session.accountName() } }
    }

    @Test
    fun a401OnSignOutMeansTheSessionWasAlreadyClosed() {
        store.value = store.value!!.copy(expiresAt = now + 600)
        server.enqueue(reply("{}", 401))
        assertTrue(runBlocking { session.signOut() })
        assertNull(store.value)
    }

    @Test
    fun signOutClearsEvenWhenTheServerDoesNotAnswer() {
        offline = true
        assertFalse(runBlocking { session.signOut() })
        assertNull(store.value)
    }
}
