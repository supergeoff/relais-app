package relay.account

import java.io.Closeable
import java.io.FilterInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Clock
import java.time.Instant
import java.util.Base64
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient

class SignInFailed(val reason: Reason) : Exception(reason.name) {
    enum class Reason { BAD_ADDRESS, REFUSED, TIMED_OUT, NOT_SAVED }
}

private const val LIFETIME_SECONDS = 600L
private const val MAX_LINE = 8192
private const val REQUEST_NANOS = 2_000_000_000L

/** Bounds the whole request: a timeout per read would let a client hold the wait one byte at a time. */
private class DeadlineInput(private val client: Socket) : FilterInputStream(client.getInputStream()) {
    private val end = System.nanoTime() + REQUEST_NANOS

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val left = (end - System.nanoTime()) / 1_000_000
        if (left <= 0) throw SocketTimeoutException()
        client.soTimeout = left.toInt()
        return super.read(buffer, offset, length)
    }
}

/** Signs in with Open WebUI's approval page: a PKCE request, then a callback on this device. */
class SignIn(http: OkHttpClient, private val clock: Clock, private val random: SecureRandom = SecureRandom()) {
    private val http = http.forCredentials()

    /**
     * Asks the server for a sign-in request and listens for its callback. [back] ends the sentence of
     * the last page that says where to go next: "dans le Terminal".
     */
    suspend fun begin(address: String, name: String, back: String): Attempt = withContext(Dispatchers.IO) {
        val server = serverAddress(address)
        val verifier = secret()
        val state = secret()
        val socket = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        try {
            val redirect = "http://127.0.0.1:${socket.localPort}/callback"
            val challenge = base64(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray()))
            val reply = http.send(
                post(
                    "$server/api/v1/auths/sessions/requests",
                    buildJsonObject {
                        put("name", name)
                        put("redirect_uri", redirect)
                        put("state", state)
                        put("code_challenge", challenge)
                    },
                ),
            )
            // Only a UUID goes into the address handed to the browser.
            val id = reply.json().string("session_id")?.takeIf { runCatching { UUID.fromString(it) }.isSuccess }
                ?: throw ServerError(reply.first)
            Attempt(http, clock, socket, server, id, verifier, state, redirect, back)
        } catch (failure: Throwable) {
            socket.close()
            throw failure
        }
    }

    private fun secret() = base64(ByteArray(32).also(random::nextBytes))

    private fun base64(bytes: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    private fun serverAddress(address: String): String {
        val url = address.toHttpUrlOrNull()
        val accepted = url != null &&
            (url.isHttps || url.host == "127.0.0.1") &&
            url.username.isEmpty() && url.password.isEmpty() &&
            url.query == null && url.fragment == null
        if (!accepted) throw SignInFailed(SignInFailed.Reason.BAD_ADDRESS)
        return url.toString().trimEnd('/')
    }
}

/** A pending sign-in. [url] is the approval page to open in a browser. */
class Attempt internal constructor(
    private val http: OkHttpClient,
    private val clock: Clock,
    private val socket: ServerSocket,
    private val server: String,
    private val sessionId: String,
    private val verifier: String,
    private val state: String,
    private val redirect: String,
    private val back: String,
) : Closeable {
    val url = "$server/auth/sessions/$sessionId"
    private val deadline: Instant = clock.instant().plusSeconds(LIFETIME_SECONDS)

    /**
     * Waits for the approval, at most as long as the server keeps the request. [save] runs before the
     * browser is told that it succeeded; when it fails, the new session is revoked.
     */
    suspend fun await(save: (Stored) -> Unit): Stored = withContext(Dispatchers.IO) {
        use {
            // Short accepts, so that the clock and a cancellation are checked.
            socket.soTimeout = 200
            var result: Stored? = null
            while (result == null) {
                ensureActive()
                if (!clock.instant().isBefore(deadline)) throw SignInFailed(SignInFailed.Reason.TIMED_OUT)
                val client = try {
                    socket.accept()
                } catch (_: SocketTimeoutException) {
                    continue
                }
                result = client.use { answer(it, save) }
            }
            result
        }
    }

    override fun close() = socket.close()

    /** Null when the request is not the callback: the wait goes on. */
    private suspend fun answer(client: Socket, save: (Stored) -> Unit): Stored? {
        val query = try {
            callback(client)
        } catch (_: IOException) {
            return null
        }
        if (query == null) {
            respond(client, "400 Bad Request", "Requête refusée.")
            return null
        }
        val failed = "La connexion a échoué. La suite se passe $back."
        try {
            val code = query.queryParameter("code") ?: throw SignInFailed(SignInFailed.Reason.REFUSED)
            val stored = exchange(code)
            try {
                save(stored)
            } catch (_: Exception) {
                revoke(stored, http, clock)
                throw SignInFailed(SignInFailed.Reason.NOT_SAVED)
            }
            respond(client, "200 OK", "Connexion réussie. Cet onglet peut être fermé. La suite se passe $back.")
            return stored
        } catch (failure: Exception) {
            respond(client, "200 OK", failed)
            throw failure
        }
    }

    /** The parameters of a `GET /callback` that carries our state. */
    private fun callback(client: Socket): HttpUrl? {
        val input = DeadlineInput(client).buffered()
        fun line(): String {
            val line = StringBuilder()
            while (line.length < MAX_LINE) {
                val byte = input.read()
                if (byte < 0 || byte == '\n'.code) break
                if (byte != '\r'.code) line.append(byte.toChar())
            }
            return line.toString()
        }
        val parts = line().split(' ')
        // The headers are read so that closing the socket does not reset the connection.
        var headers = 0
        while (headers++ < 100 && line().isNotEmpty()) continue
        if (parts.size != 3 || parts[0] != "GET" || !parts[1].startsWith("/callback?")) return null
        val url = runCatching { "http://127.0.0.1${parts[1]}".toHttpUrl() }.getOrNull() ?: return null
        val given = url.queryParameter("state") ?: return null
        return url.takeIf { MessageDigest.isEqual(given.toByteArray(), state.toByteArray()) }
    }

    private fun exchange(code: String): Stored {
        val reply = http.send(
            post(
                "$server/api/v1/auths/sessions/exchange",
                buildJsonObject {
                    put("session_id", sessionId)
                    put("code", code)
                    put("code_verifier", verifier)
                    put("redirect_uri", redirect)
                },
            ),
        )
        if (reply.first == 401 || reply.first == 403) throw SignInFailed(SignInFailed.Reason.REFUSED)
        return reply.credentials(server)
    }

    /** A browser that left does not undo the sign-in. */
    private fun respond(client: Socket, status: String, text: String) {
        val body = "<!doctype html><meta charset=\"utf-8\"><title>Relais du badge</title><p>$text</p>".toByteArray()
        val head = "HTTP/1.1 $status\r\nContent-Type: text/html; charset=utf-8\r\n" +
            "Content-Length: ${body.size}\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n"
        try {
            client.getOutputStream().apply {
                write(head.toByteArray())
                write(body)
                flush()
            }
        } catch (_: IOException) {
        }
    }
}
