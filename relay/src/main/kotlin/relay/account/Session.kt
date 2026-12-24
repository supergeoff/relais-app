package relay.account

import java.time.Clock
import java.util.UUID
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.Request

/** The account session as kept on the device. [server] has no trailing slash, [expiresAt] is in epoch seconds. */
data class Stored(
    val server: String,
    val sessionId: String,
    val accessToken: String,
    val expiresAt: Long,
    val refreshToken: String,
    /** Set while a refresh has no known reply: it must be replayed with the same identifier. */
    val pendingRequestId: String? = null,
    /** When the session itself ends, in epoch seconds, if the server says it. */
    val refreshExpiresAt: Long? = null,
) {
    override fun toString() = "Stored(expiresAt=$expiresAt, pending=${pendingRequestId != null}, secrets hidden)"

    fun toJson(): String = buildJsonObject {
        put("server", server)
        put("session_id", sessionId)
        put("access_token", accessToken)
        put("expires_at", expiresAt)
        put("refresh_token", refreshToken)
        pendingRequestId?.let { put("pending_request_id", it) }
        refreshExpiresAt?.let { put("refresh_expires_at", it) }
    }.toString()

    companion object {
        /** Null when the text is not a stored session. */
        fun fromJson(text: String): Stored? = runCatching {
            val json = Json.parseToJsonElement(text).jsonObject
            Stored(
                json.string("server")!!,
                json.string("session_id")!!,
                json.string("access_token")!!,
                json.long("expires_at")!!,
                json.string("refresh_token")!!,
                json.string("pending_request_id"),
                json.long("refresh_expires_at"),
            )
        }.getOrNull()
    }
}

/** [save] must be durable when it returns: the server revokes a session whose refresh token is lost. */
interface SessionStore {
    fun load(): Stored?
    fun save(value: Stored)
    fun clear()
}

/**
 * Revokes a session that no store keeps any more, or never did. A renewal it needs first stays in memory.
 * False when the server did not confirm.
 */
suspend fun revoke(session: Stored, http: OkHttpClient, clock: Clock): Boolean {
    val memory = object : SessionStore {
        var value: Stored? = session
        override fun load() = value
        override fun save(value: Stored) {
            this.value = value
        }
        override fun clear() {
            value = null
        }
    }
    return Session(memory, http, clock).signOut()
}

/** There is no session, or the server no longer accepts it. */
class SessionExpired : Exception("session expired")

/**
 * The only owner of the refresh token. One instance, in one process, per store: two of them would
 * replay a token and get the session revoked.
 */
class Session(private val store: SessionStore, http: OkHttpClient, private val clock: Clock) {
    private val http = http.forCredentials()
    private val mutex = Mutex()

    /** An access token still valid for [minValid], renewed first when needed. */
    suspend fun token(minValid: Duration): String = mutex.withLock {
        val stored = store.load() ?: throw SessionExpired()
        if (stored.expiresAt - clock.instant().epochSecond >= minValid.inWholeSeconds) {
            stored.accessToken
        } else {
            // Once sent, the reply holds the only valid refresh token: it is read and saved whatever happens.
            withContext(NonCancellable + Dispatchers.IO) { refresh(stored).accessToken }
        }
    }

    private fun refresh(stored: Stored): Stored {
        val requestId = stored.pendingRequestId ?: UUID.randomUUID().toString()
        store.save(stored.copy(pendingRequestId = requestId))
        val request = post(
            "${stored.server}/api/v1/auths/sessions/refresh",
            buildJsonObject {
                put("refresh_token", stored.refreshToken)
                put("request_id", requestId)
            },
        )
        // With the same request id, the server answers a repeated renewal with the same reply.
        val reply = try {
            http.send(request)
        } catch (_: ServerUnreachable) {
            http.send(request)
        }
        if (reply.first == 401) {
            store.clear()
            throw SessionExpired()
        }
        return reply.credentials(stored.server).also(store::save)
    }

    /** The address of the signed-in server, without trailing slash. */
    fun server(): String = store.load()?.server ?: throw SessionExpired()

    suspend fun accountName(): String {
        val reply = authorized { server, request -> request.url("$server/api/v1/auths/") }
        if (reply.first == 401) throw SessionExpired()
        return reply.json().string("name") ?: throw ServerError(200)
    }

    suspend fun serverVersion(): String {
        val server = store.load()?.server ?: throw SessionExpired()
        return withContext(Dispatchers.IO) {
            http.send(Request.Builder().url("$server/api/version").build()).json().string("version")
        } ?: throw ServerError(200)
    }

    /** Forgets the session in every case. False when the server did not confirm that it revoked it. */
    suspend fun signOut(): Boolean = try {
        val id = store.load()?.sessionId ?: throw SessionExpired()
        val status = authorized { server, request -> request.url("$server/api/v1/auths/sessions/$id").delete() }.first
        // 401: the server already closed it.
        status == 200 || status == 401 || status == 404
    } catch (_: SessionExpired) {
        true
    } catch (_: ServerError) {
        false
    } catch (_: ServerUnreachable) {
        false
    } finally {
        mutex.withLock { store.clear() }
    }

    private suspend fun authorized(build: (String, Request.Builder) -> Request.Builder): Pair<Int, String> {
        val token = token(30.seconds)
        val server = store.load()?.server ?: throw SessionExpired()
        val request = build(server, Request.Builder()).header("Authorization", "Bearer $token").build()
        return withContext(Dispatchers.IO) { http.send(request) }
    }
}
