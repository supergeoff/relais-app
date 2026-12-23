package relay.call

import java.util.Base64
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import mockwebserver3.MockResponse
import okhttp3.WebSocket
import okhttp3.WebSocketListener

fun event(type: String, fields: JsonObjectBuilder.() -> Unit = {}): JsonObject = buildJsonObject {
    put("type", type)
    fields()
}

fun JsonObject.kind(): String = getValue("type").jsonPrimitive.content

fun JsonObject.value(name: String): String = getValue(name).jsonPrimitive.content

/** The bytes of microphone audio in an `input_audio_buffer.append`. */
fun JsonObject.pcm(): ByteArray = Base64.getDecoder().decode(value("audio"))

/**
 * The server's side of one call. It refuses what `CallProtocol.command` refuses, and a second response
 * while one is active, which the provider refuses. [push] delivers an event to the client.
 */
class FakeRealtime(private val close: () -> Unit = {}, private val push: (JsonObject) -> Unit) {
    /** Every command received, `bridge.ping` included. */
    val received = mutableListOf<JsonObject>()
    val refused = mutableListOf<String>()
    var onCommand: (JsonObject) -> Unit = {}
    var answersPings = true

    private val transcripts = mutableSetOf<String>()
    private val requested = mutableSetOf<String>()
    private val responses = mutableSetOf<String>()
    private val finished = mutableSetOf<String>()
    private val functions = mutableSetOf<String>()
    private val animationCalls = mutableMapOf<String, String>()
    private val animationResponses = mutableSetOf<String>()
    private val results = mutableSetOf<String>()
    private val audio = mutableMapOf<Pair<String, Long>, Long>()
    private var active = false

    fun emit(event: JsonObject) {
        when (event.kind()) {
            "conversation.item.input_audio_transcription.completed" ->
                if (event.value("transcript").isNotBlank()) transcripts += event.value("item_id")
            "response.created" -> {
                responses += event.getValue("response").jsonObject.value("id")
                active = true
            }
            "response.done" -> {
                finished += event.getValue("response").jsonObject.value("id")
                active = false
            }
            "response.output_item.done" -> {
                val item = event.getValue("item").jsonObject
                if (item.value("name") == "play_animation") {
                    animationCalls[item.value("call_id")] = event.value("response_id")
                    animationResponses += event.value("response_id")
                } else {
                    functions += item.value("call_id")
                }
            }
            "response.output_audio.delta" -> {
                val key = event.value("item_id") to event.getValue("content_index").jsonPrimitive.long
                audio[key] = (audio[key] ?: 0) + Base64.getDecoder().decode(event.value("delta")).size / 2
            }
        }
        push(event)
        // The server closes the call after any error it does not mark as harmless.
        if (event.kind() == "bridge.error" && event.isFatal()) close()
    }

    fun receive(command: JsonObject) {
        received += command
        if (command == event("bridge.ping")) {
            if (answersPings) push(event("bridge.pong"))
            return
        }
        val problem = runCatching { check(command) }.getOrElse { "malformed command" }
        if (problem != null) {
            refused += "${command["type"]}: $problem"
            emit(
                event("bridge.error") {
                    put("message", problem)
                    // The one refusal that leaves the call open.
                    if (command["type"] == JsonPrimitive("conversation.item.truncate")) put("fatal", false)
                },
            )
            return
        }
        onCommand(command)
    }

    private fun shaped(command: JsonObject, vararg fields: String) = command.keys == setOf("type", *fields)

    private fun JsonObject.text(name: String): String =
        (getValue(name) as JsonPrimitive).also { require(it.isString) }.content

    private fun JsonObject.integer(name: String): Long =
        (getValue(name) as JsonPrimitive).also { require(!it.isString) }.long

    private fun check(command: JsonObject): String? = when (command.text("type")) {
        "input_audio_buffer.append" -> {
            val size = if (shaped(command, "audio")) command.pcm().size else 0
            "Invalid microphone audio".takeIf { size == 0 || size > 48_000 || size % 2 != 0 }
        }
        "input_audio_buffer.commit", "input_audio_buffer.clear" -> "Unsupported".takeIf { !shaped(command) }
        "response.cancel" ->
            "Unknown response".takeIf { !shaped(command, "response_id") || command.text("response_id") !in responses }
        "conversation.item.truncate" -> {
            val valid = shaped(command, "item_id", "content_index", "audio_end_ms") &&
                audio[command.text("item_id") to command.integer("content_index")]
                    ?.let { command.integer("audio_end_ms") in 0..it * 1000 / 24_000 } == true
            "Invalid playback position".takeIf { !valid }
        }
        "bridge.context" -> "Invalid call history".takeIf { !shaped(command, "messages") || !history(command) }
        "bridge.animation.result" -> {
            val valid = shaped(command, "call_id", "status") &&
                command.text("status") in setOf("started", "busy", "unavailable", "cancelled") &&
                animationCalls.remove(command.text("call_id")) != null
            "Invalid animation result".takeIf { !valid }
        }
        "bridge.animation.respond" -> {
            val id = if (shaped(command, "response_id")) command.text("response_id") else ""
            val valid = id in finished && id !in animationCalls.values && animationResponses.remove(id)
            if (valid) start() else "Animation response is not ready"
        }
        "bridge.result" -> {
            val valid = shaped(command, "call_id", "status", "answer") &&
                command.text("status") in setOf("completed", "failed", "cancelled", "deferred") &&
                command.text("answer").length <= 100_000 &&
                functions.remove(command.text("call_id"))
            if (valid) results += command.text("call_id")
            "Invalid function result".takeIf { !valid }
        }
        "bridge.respond" -> when {
            shaped(command, "item_id") -> {
                val id = command.text("item_id")
                if (id in transcripts && requested.add(id)) start() else "Unknown or already answered input"
            }
            shaped(command, "call_id") ->
                if (results.remove(command.text("call_id"))) start() else "Function result is not ready"
            else -> "Unsupported call command"
        }
        "bridge.status" -> {
            val valid = shaped(command, "status") && command.text("status") in setOf("working", "approval", "deferred")
            if (valid) start() else "Unsupported call command"
        }
        else -> "Unsupported call command"
    }

    private fun history(command: JsonObject): Boolean {
        val messages = command.getValue("messages") as JsonArray
        val sizes = messages.map { entry ->
            val message = entry.jsonObject
            if (message.keys != setOf("role", "content")) return false
            if (message.text("role") !in setOf("user", "assistant")) return false
            message.text("content").length
        }
        return messages.size <= 100 && sizes.all { it <= 32_000 } && sizes.sum() <= 64_000
    }

    private fun start(): String? {
        if (active) return "a response is already active"
        active = true
        return null
    }

    /** A heard segment. A null [text] is a failed transcription. */
    fun hear(itemId: String, text: String?) {
        started(itemId)
        stopped(itemId)
        transcribed(itemId, text)
    }

    fun started(itemId: String) = emit(event("input_audio_buffer.speech_started") { put("item_id", itemId) })

    fun stopped(itemId: String) = emit(event("input_audio_buffer.speech_stopped") { put("item_id", itemId) })

    /** As the server does, an empty or failed segment is then removed from the conversation. */
    fun transcribed(itemId: String, text: String?) {
        val outcome = if (text == null) "failed" else "completed"
        emit(
            event("conversation.item.input_audio_transcription.$outcome") {
                put("item_id", itemId)
                if (text != null) put("transcript", text)
            },
        )
        if (text.isNullOrBlank()) emit(event("conversation.item.deleted") { put("item_id", itemId) })
    }

    fun created(responseId: String, metadata: Pair<String, String>? = null) = emit(
        event("response.created") {
            putJsonObject("response") {
                put("id", responseId)
                if (metadata != null) putJsonObject("metadata") { put(metadata.first, metadata.second) }
            }
        },
    )

    fun speak(responseId: String, text: String, millis: Int = 100) {
        emit(
            event("response.output_audio.delta") {
                put("response_id", responseId)
                put("item_id", "speech-$responseId")
                put("content_index", 0)
                put("delta", Base64.getEncoder().encodeToString(ByteArray(millis * 48)))
            },
        )
        emit(
            event("response.output_audio_transcript.done") {
                put("response_id", responseId)
                put("item_id", "speech-$responseId")
                put("transcript", text)
            },
        )
    }

    fun delegate(responseId: String, callId: String, request: String) = emit(
        event("response.output_item.done") {
            put("response_id", responseId)
            putJsonObject("item") {
                put("type", "function_call")
                put("status", "completed")
                put("name", "generate_chat_completion")
                put("call_id", callId)
                put("arguments", buildJsonObject { put("request", request) }.toString())
            }
        },
    )

    fun gesture(responseId: String, callId: String) = emit(
        event("response.output_item.done") {
            put("response_id", responseId)
            putJsonObject("item") {
                put("type", "function_call")
                put("status", "completed")
                put("name", "play_animation")
                put("call_id", callId)
                put("arguments", buildJsonObject { put("name", "wave") }.toString())
            }
        },
    )

    fun done(responseId: String, status: String = "completed") = emit(
        event("response.done") {
            putJsonObject("response") {
                put("id", responseId)
                put("status", status)
            }
        },
    )
}

/** The fake server without a socket, for tests in virtual time. */
class FakeBridge(private val refusal: Exception? = null) : Bridge {
    private val incoming = Channel<JsonObject>(Channel.UNLIMITED)
    val server = FakeRealtime(close = { incoming.close(BridgeFailed(1000)) }) { incoming.trySend(it) }
    var auth: Auth? = null
    var closed = false
    var openGate: suspend () -> Unit = {}
    override val events = incoming.receiveAsFlow()

    override suspend fun open(auth: Auth): Ready {
        this.auth = auth
        openGate()
        refusal?.let { throw it }
        return Ready("voice-model", "voice")
    }

    override fun send(command: Command) {
        if (!closed) server.receive(command.toJson())
    }

    override suspend fun close() {
        closed = true
        incoming.close()
    }

    /** The connection is lost. */
    fun lose(cause: Exception) {
        incoming.close(cause)
    }
}

/** The fake server behind a real WebSocket, for MockWebServer. */
class FakeSocket(private val script: (FakeRealtime) -> Unit = {}) : WebSocketListener() {
    @Volatile var auth: JsonObject? = null
    lateinit var server: FakeRealtime
    lateinit var socket: WebSocket

    fun response(): MockResponse = MockResponse.Builder().webSocketUpgrade(this).build()

    override fun onMessage(webSocket: WebSocket, text: String) {
        val message = Json.parseToJsonElement(text).jsonObject
        if (auth == null) {
            auth = message
            socket = webSocket
            server = FakeRealtime(close = { webSocket.close(1000, null) }) { webSocket.send(it.toString()) }.also(script)
            webSocket.send(
                event("bridge.ready") {
                    put("model", "voice-model")
                    put("voice", "voice")
                    put("sample_rate", 24_000)
                }.toString(),
            )
        } else {
            server.receive(message)
        }
    }

    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
        webSocket.close(1000, null)
    }
}
