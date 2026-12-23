package relay.account

import java.io.IOException
import java.net.ConnectException
import java.net.UnknownHostException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.CookieJar
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

// No exception here keeps a cause or a text from the network: both often carry the server name or a token.

/** The server answered, but not with what was expected. */
class ServerError(val status: Int) : Exception("HTTP $status")

/** [unsent] says that the request surely never left: the connection itself was refused. */
class ServerUnreachable(val unsent: Boolean = false) : Exception("server unreachable")

/** A redirect or a cookie could send a token elsewhere, or make the server take the app for a browser. */
internal fun OkHttpClient.forCredentials(): OkHttpClient = newBuilder()
    .followRedirects(false)
    .followSslRedirects(false)
    // OkHttp would silently send a POST again when its reply is lost.
    .retryOnConnectionFailure(false)
    .cookieJar(CookieJar.NO_COOKIES)
    // A title or a first byte may take longer than the 10 s that OkHttp allows.
    .readTimeout(java.time.Duration.ofSeconds(30))
    .callTimeout(java.time.Duration.ofSeconds(30))
    .build()

internal fun post(url: String, body: JsonObject): Request =
    Request.Builder().url(url).post(body.toString().toRequestBody("application/json".toMediaType())).build()

/**
 * Blocking. Returns the status and the body. A connection kept for reuse may be dead, so a request that
 * changes nothing is sent once more.
 */
internal fun OkHttpClient.send(request: Request): Pair<Int, String> = try {
    sendOnce(request)
} catch (lost: ServerUnreachable) {
    if (request.method == "GET") sendOnce(request) else throw lost
}

private fun OkHttpClient.sendOnce(request: Request): Pair<Int, String> = try {
    newCall(request).execute().use { it.code to it.body.string() }
} catch (failure: IOException) {
    throw ServerUnreachable(unsent = failure is ConnectException || failure is UnknownHostException)
}

internal fun Pair<Int, String>.json(): JsonObject {
    if (first != 200) throw ServerError(first)
    return try {
        Json.parseToJsonElement(second).jsonObject
    } catch (_: IllegalArgumentException) {
        throw ServerError(first)
    }
}

internal fun JsonObject.string(name: String): String? =
    runCatching { get(name)?.jsonPrimitive?.takeIf { it.isString }?.contentOrNull }.getOrNull()

internal fun JsonObject.long(name: String): Long? = runCatching { get(name)?.jsonPrimitive?.longOrNull }.getOrNull()

/** Reads the credentials returned by `exchange` and `refresh`. */
internal fun Pair<Int, String>.credentials(server: String): Stored {
    val reply = json()
    fun missing(): Nothing = throw ServerError(first)
    return Stored(
        server = server,
        sessionId = reply.string("session_id") ?: missing(),
        accessToken = reply.string("token") ?: missing(),
        expiresAt = reply.long("expires_at") ?: missing(),
        refreshToken = reply.string("refresh_token") ?: missing(),
        refreshExpiresAt = reply.long("refresh_expires_at"),
    )
}
