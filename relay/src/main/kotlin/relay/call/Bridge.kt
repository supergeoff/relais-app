package relay.call

import java.io.IOException
import java.net.ProtocolException
import java.util.Base64
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import relay.account.SessionExpired
import relay.account.forCredentials
import relay.account.long
import relay.account.string

/** What opens a call. The token travels in the first message, never in the address. */
class Auth(
    val server: String,
    val token: String,
    val modelId: String,
    val chatId: String? = null,
    val machineId: String? = null,
) {
    override fun toString() = "Auth(secrets hidden)"
}

data class Ready(val model: String, val voice: String)

/** A line of the conversation given to the voice. [role] is `user` or `assistant`. */
data class Line(val role: String, val content: String)

/** The commands the server accepts, each with exactly its fields: any other one ends the call. */
sealed class Command(private val type: String) {
    class Append(val pcm24k: ByteArray) : Command("input_audio_buffer.append")
    data object Ping : Command("bridge.ping")
    data class Cancel(val responseId: String) : Command("response.cancel")
    data class Truncate(val itemId: String, val contentIndex: Long, val audioEndMs: Long) :
        Command("conversation.item.truncate")
    data class Context(val messages: List<Line>) : Command("bridge.context")
    data class RespondInput(val itemId: String) : Command("bridge.respond")
    data class RespondResult(val callId: String) : Command("bridge.respond")
    data class Result(val callId: String, val status: String, val answer: String) : Command("bridge.result")
    data class Status(val status: String) : Command("bridge.status")
    data class AnimationResult(val callId: String, val status: String) : Command("bridge.animation.result")
    data class AnimationRespond(val responseId: String) : Command("bridge.animation.respond")

    fun toJson(): JsonObject = buildJsonObject {
        put("type", type)
        when (val command = this@Command) {
            is Append -> put("audio", Base64.getEncoder().encodeToString(command.pcm24k))
            Ping -> Unit
            is Cancel -> put("response_id", command.responseId)
            is Truncate -> {
                put("item_id", command.itemId)
                put("content_index", command.contentIndex)
                put("audio_end_ms", command.audioEndMs)
            }
            is Context -> putJsonArray("messages") {
                command.messages.forEach { line ->
                    addJsonObject {
                        put("role", line.role)
                        put("content", line.content)
                    }
                }
            }
            is RespondInput -> put("item_id", command.itemId)
            is RespondResult -> put("call_id", command.callId)
            is Result -> {
                put("call_id", command.callId)
                put("status", command.status)
                put("answer", command.answer)
            }
            is Status -> put("status", command.status)
            is AnimationResult -> {
                put("call_id", command.callId)
                put("status", command.status)
            }
            is AnimationRespond -> put("response_id", command.responseId)
        }
    }
}

/** Why the server refused a call. Its own words are not kept. */
enum class Refusal { DISABLED, NOT_ALLOWED, MODEL, SETUP, REQUEST_REFUSED, EXPIRED, PROVIDER_LOST, OTHER }

/** How a call was lost. */
enum class Loss { NETWORK, TIMEOUT, PROTOCOL, REFUSED }

/** The connection was refused or lost. [code] is the HTTP status before the upgrade, the close code after it. */
class BridgeFailed(
    val code: Int? = null,
    val refusal: Refusal? = null,
    val loss: Loss = if (refusal != null) Loss.REFUSED else Loss.NETWORK,
) :
    Exception(listOfNotNull("bridge failed", code, refusal).joinToString(" "))

/** One connection to the server's voice. It is opened once. */
interface Bridge {
    suspend fun open(auth: Auth): Ready

    /** What the server sends after `bridge.ready`. Collected once; it throws when the connection is lost. */
    val events: Flow<JsonObject>

    fun send(command: Command)

    suspend fun close()
}

class SocketBridge(http: OkHttpClient) : Bridge {
    // The socket keeps the delays of the client it was given.
    private val http = http.forCredentials().newBuilder()
        .callTimeout(java.time.Duration.ZERO)
        .readTimeout(java.time.Duration.ofMillis(http.readTimeoutMillis.toLong()))
        .build()
    private val ready = CompletableDeferred<Ready>()
    private val incoming = Channel<JsonObject>(Channel.UNLIMITED)
    private var socket: WebSocket? = null

    override val events: Flow<JsonObject> = incoming.receiveAsFlow()

    override suspend fun open(auth: Auth): Ready {
        val request = Request.Builder().url("${auth.server}/api/v1/audio/realtime").build()
        val socket = http.newWebSocket(request, listener(auth)).also { socket = it }
        var opened = false
        try {
            return ready.await().also { opened = true }
        } finally {
            if (!opened) socket.cancel()
        }
    }

    override fun send(command: Command) {
        socket?.send(command.toJson().toString())
    }

    override suspend fun close() {
        incoming.close()
        socket?.let { if (!it.close(1000, null)) it.cancel() }
    }

    private fun listener(auth: Auth) = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            val message = buildJsonObject {
                put("type", "auth")
                put("token", auth.token)
                put("model_id", auth.modelId)
                auth.chatId?.let { put("chat_id", it) }
                auth.machineId?.let { put("machine_id", it) }
            }
            webSocket.send(message.toString())
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            val event = runCatching { Json.parseToJsonElement(text).jsonObject }.getOrNull()
                ?: return fail(BridgeFailed(loss = Loss.PROTOCOL))
            if (ready.isCompleted) {
                incoming.trySend(event)
                return
            }
            when (event.string("type")) {
                "bridge.ready" -> {
                    if (event.long("sample_rate") != 24_000L) return fail(BridgeFailed(loss = Loss.PROTOCOL))
                    ready.complete(Ready(event.string("model").orEmpty(), event.string("voice").orEmpty()))
                }
                "bridge.error" -> fail(refused(event.string("message").orEmpty()))
            }
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(1000, null)
            fail(BridgeFailed(code))
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            val status = response?.code?.takeIf { it != 101 }
            val loss = when {
                status != null -> Loss.REFUSED
                t is ProtocolException || t !is IOException -> Loss.PROTOCOL
                else -> Loss.NETWORK
            }
            fail(BridgeFailed(status, loss = loss))
        }

        private fun fail(failure: Exception) {
            ready.completeExceptionally(failure)
            incoming.close(failure)
        }
    }

    /** The server's own refusals are fixed sentences (`routers/audio/realtime.py`). */
    private fun refused(message: String): Exception = when {
        message.startsWith("Authentication") -> SessionExpired()
        message == "Voice provider connection closed" -> BridgeFailed(refusal = Refusal.PROVIDER_LOST)
        "disabled" in message -> BridgeFailed(refusal = Refusal.DISABLED)
        "permission" in message -> BridgeFailed(refusal = Refusal.NOT_ALLOWED)
        "model access" in message || "chat model" in message -> BridgeFailed(refusal = Refusal.MODEL)
        "Configure" in message || "provider" in message.lowercase() -> BridgeFailed(refusal = Refusal.SETUP)
        else -> BridgeFailed(refusal = Refusal.OTHER)
    }
}

/** The server's sentences for an error that ends a call under way (`routers/audio/realtime.py`). */
internal fun refusalDuringCall(message: String): Refusal = when {
    message == "Voice provider rejected a request" -> Refusal.REQUEST_REFUSED
    message.startsWith("Call authorization") || message.startsWith("Call permission") ||
        message.startsWith("Call session expired") -> Refusal.EXPIRED
    message == "Voice provider connection closed" -> Refusal.PROVIDER_LOST
    else -> Refusal.OTHER
}

/** Only an error that the server marks `fatal: false` leaves the call open. */
internal fun JsonObject.isFatal(): Boolean =
    runCatching { get("fatal")?.jsonPrimitive?.booleanOrNull }.getOrNull() != false
