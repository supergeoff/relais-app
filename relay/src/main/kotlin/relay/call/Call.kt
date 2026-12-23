package relay.call

import java.time.Clock
import java.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import relay.account.SessionExpired
import relay.account.long
import relay.account.string

/** What one take, from `start` to `send`, gave. */
sealed interface Take {
    data class Understood(val text: String, val lastItemId: String, val itemIds: List<String>) : Take
    data object NotUnderstood : Take

    /** The call failed, or the text would be partial. */
    data object Unavailable : Take
}

sealed interface CallEvent {
    data class Opened(val model: String, val voice: String) : CallEvent

    /** The type of each event from the server, for the logs. */
    data class Received(val type: String) : CallEvent
    data class SegmentStarted(val itemId: String) : CallEvent

    /** [itemId] and [callId] say what the response answers. Without a request of ours, [requested] is false. */
    data class ResponseStarted(
        val responseId: String,
        val itemId: String?,
        val callId: String?,
        val requested: Boolean,
    ) : CallEvent

    data class Said(val responseId: String, val itemId: String, val text: String) : CallEvent

    /** PCM 16 bit mono at 24 kHz. */
    class Audio(val responseId: String, val itemId: String, val contentIndex: Long, val pcm: ByteArray) : CallEvent

    data class ResponseDone(val responseId: String, val status: String) : CallEvent

    /** The voice delegates to the chat model. [Call.result] answers it. [itemId] is the input it comes from. */
    data class FunctionRequested(val responseId: String, val callId: String, val itemId: String?, val request: String) :
        CallEvent

    /** A non-fatal error from the server. */
    data object Warning : CallEvent

    /** [cause] is null when the call was closed on purpose. Only its class may be written to a log. */
    data class Closed(val cause: Throwable?) : CallEvent
}

// Times are in milliseconds, sizes in bytes of PCM 16 bit.
private const val TICK = 100L
private const val SILENCE_BLOCK = 200L
private const val MIN_SILENCE = 800L
private const val MAX_SILENCE = 3_000L
private const val QUIET = 700L
private const val NO_SPEECH = 1_500L
private const val TRANSCRIPTION = 15_000L
private const val PING = 10_000L
private const val PONG = 45_000L
private const val OPENING = 45_000L
private val RETRIES = listOf(2_000L, 4_000L)
private const val VOICE_BLOCK = 1_920 // 40 ms at 24 kHz
private const val MAX_WAITING = 30 * 48_000

/**
 * One voice call at a time with the server, opened by the first take and again after it closed.
 * One coroutine owns the state: every method and every server event goes through its queue.
 */
class Call(
    private val scope: CoroutineScope,
    private val clock: Clock,
    private val bridges: () -> Bridge,
    private val auth: suspend () -> Auth,
    private val context: () -> List<Line> = { emptyList() },
) {
    private class Segment(val itemId: String) {
        var stopped = false
        var done = false
        var failed = false
        var text = ""
    }

    private class OpenTake {
        val resampler = Resampler()
        var block = ByteArray(0)
        val segments = LinkedHashMap<String, Segment>()
        val result = CompletableDeferred<Take>()
        var ended = false
        var partial = false
        /** When the last voice left on a ready call: every delay of the end starts here. */
        var since: Long? = null
        var silences = 0
        var lastStart = 0L
    }

    private class Response(val inputId: String?, val callId: String?) {
        var done = false
        var audio = false
        var idle = false
        var spoke = false
        var animation = false
        var delegated = false
    }

    /** The state of one connection, dropped as a whole. */
    private inner class Connection {
        var bridge: Bridge? = null
        val jobs = mutableListOf<Job>()
        val waiting = ArrayDeque<ByteArray>()
        var waitingBytes = 0
        val hearing = mutableSetOf<String>()
        val heard = mutableSetOf<String>()
        val responses = mutableMapOf<String, Response>()
        val functions = mutableSetOf<String>()
        val queue = ArrayDeque<Command>()
        var requested = false
        var current: Response? = null
        var sentContext = emptyList<Line>()
        var lastPing = 0L
        var lastPong = 0L
    }

    private val inbox = Channel<() -> Unit>(Channel.UNLIMITED)
    private val out = Channel<CallEvent>(Channel.UNLIMITED)
    val events: Flow<CallEvent> = out.receiveAsFlow()

    private var connection: Connection? = null
    private var take: OpenTake? = null
    private val ending = mutableListOf<OpenTake>()

    init {
        scope.launch { for (action in inbox) action() }
    }

    private fun act(action: () -> Unit) {
        inbox.trySend(action)
    }

    fun startTake() = act {
        take?.takeIf { !it.ended }?.result?.complete(Take.Unavailable)
        take = OpenTake()
        if (connection == null) connect()
    }

    fun audio(pcm16k: ByteArray) {
        val copy = pcm16k.copyOf()
        act {
            val open = take?.takeIf { !it.ended && !it.result.isCompleted } ?: return@act
            var voice = open.block + open.resampler.convert(copy)
            while (voice.size >= VOICE_BLOCK) {
                voice(open, voice.copyOf(VOICE_BLOCK))
                voice = voice.copyOfRange(VOICE_BLOCK, voice.size)
            }
            open.block = voice
        }
    }

    /** `send`: returns once the whole take is transcribed, or cannot be. */
    suspend fun endTake(): Take {
        val result = CompletableDeferred<Deferred<Take>>()
        act {
            val open = take
            if (open == null || open.ended) {
                result.complete(CompletableDeferred(Take.NotUnderstood))
                return@act
            }
            if (open.block.isNotEmpty() && !open.result.isCompleted) voice(open, open.block)
            open.ended = true
            if (!open.result.isCompleted) {
                if (connection?.bridge != null) open.since = clock.millis()
                ending += open
                tick()
            }
            result.complete(open.result)
        }
        return result.await().await()
    }

    /** Asks the voice to answer a take, once no other response is under way. */
    fun respond(take: Take.Understood) = act {
        val open = connection ?: return@act
        // An item of an earlier call is unknown to the server, which would end this one.
        if (take.lastItemId !in open.heard) return@act
        // The newest reply hears every transcript: older unsent ones are redundant.
        open.queue.removeAll { it is Command.RespondInput }
        open.queue.addFirst(Command.RespondInput(take.lastItemId))
        flush()
    }

    /** Answers [CallEvent.FunctionRequested]. [status] is `completed`, `failed`, `cancelled` or `deferred`. */
    fun result(callId: String, status: String, answer: String, speak: Boolean = true) = act {
        val open = connection ?: return@act
        if (!open.functions.remove(callId)) return@act
        open.bridge?.send(Command.Result(callId, status, answer.take(100_000)))
        if (speak) open.queue.add(Command.RespondResult(callId))
        flush()
    }

    /** The sound of a finished response was played, cut or ignored: the next one may be asked. */
    fun playbackIdle(responseId: String) = act {
        connection?.responses?.get(responseId)?.idle = true
        flush()
    }

    /** Throws the take away with its call: nothing of it can be written, and the next call is new. */
    suspend fun discard() = close()

    suspend fun close() {
        val closed = CompletableDeferred<Unit>()
        act {
            take?.result?.complete(Take.Unavailable)
            take = null
            drop(null)
            closed.complete(Unit)
        }
        closed.await()
    }

    private fun connect() {
        val opening = Connection()
        connection = opening
        opening.jobs += scope.launch {
            var failure: Throwable = BridgeFailed()
            for (attempt in 0..RETRIES.size) {
                if (attempt > 0) delay(RETRIES[attempt - 1])
                val bridge = bridges()
                var opened = false
                try {
                    val ready = withTimeoutOrNull(OPENING) { bridge.open(auth()) } ?: throw BridgeFailed()
                    opened = true
                    act { if (connection === opening) ready(opening, bridge, ready) else scope.launch { bridge.close() } }
                    return@launch
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (error: Exception) {
                    failure = error
                    if (error is SessionExpired) break
                } finally {
                    if (!opened) withContext(NonCancellable) { bridge.close() }
                }
            }
            act { if (connection === opening) drop(failure) }
        }
    }

    private fun ready(open: Connection, bridge: Bridge, ready: Ready) {
        open.bridge = bridge
        val now = clock.millis()
        open.lastPing = now
        open.lastPong = now
        open.jobs += scope.launch {
            var cause: Throwable = BridgeFailed()
            try {
                bridge.events.collect { event -> act { if (connection === open) receive(open, event) } }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (error: Exception) {
                cause = error
            }
            act { if (connection === open) drop(cause) }
        }
        open.jobs += scope.launch {
            while (true) {
                delay(TICK)
                act { if (connection === open) tick() }
            }
        }
        out.trySend(CallEvent.Opened(ready.model, ready.voice))
        syncContext(open)
        while (open.waiting.isNotEmpty()) bridge.send(Command.Append(open.waiting.removeFirst()))
        open.waitingBytes = 0
        ending.forEach { it.since = now }
        tick()
    }

    private fun voice(of: OpenTake, block: ByteArray) {
        val open = connection ?: return
        val bridge = open.bridge
        if (bridge != null) {
            bridge.send(Command.Append(block))
        } else if (open.waitingBytes + block.size <= MAX_WAITING) {
            open.waiting.add(block)
            open.waitingBytes += block.size
        } else {
            of.partial = true
        }
    }

    private fun drop(cause: Throwable?) {
        val open = connection ?: return
        connection = null
        open.jobs.forEach { it.cancel() }
        open.bridge?.let { bridge -> scope.launch { bridge.close() } }
        ending.forEach { it.result.complete(Take.Unavailable) }
        ending.clear()
        // A take still being spoken has lost its beginning.
        take?.result?.complete(Take.Unavailable)
        out.trySend(CallEvent.Closed(cause))
    }

    private fun tick() {
        val open = connection ?: return
        val bridge = open.bridge ?: return
        val now = clock.millis()
        if (now - open.lastPong > PONG) return drop(BridgeFailed())
        if (now - open.lastPing >= PING) {
            open.lastPing = now
            bridge.send(Command.Ping)
        }
        for (ended in ending.toList()) {
            val since = ended.since ?: continue
            val elapsed = now - since
            val segments = ended.segments.values
            val pending = segments.any { !it.done }
            // Silence at the real pace: the server detects the end of speech in the audio it receives.
            // Never under the voice of a newer take.
            val more = elapsed < MAX_SILENCE &&
                (ended.silences * SILENCE_BLOCK < MIN_SILENCE || segments.any { !it.stopped })
            if (ended === take && more && elapsed >= ended.silences * SILENCE_BLOCK) {
                ended.silences++
                bridge.send(Command.Append(ByteArray((SILENCE_BLOCK * 48).toInt())))
            }
            when {
                segments.isEmpty() -> if (elapsed >= NO_SPEECH) finish(ended, Take.NotUnderstood)
                pending -> if (elapsed >= TRANSCRIPTION) return drop(BridgeFailed())
                elapsed >= MIN_SILENCE && now - maxOf(since, ended.lastStart) >= QUIET -> finish(ended, understood(ended))
            }
        }
        flush()
    }

    private fun understood(ended: OpenTake): Take {
        val segments = ended.segments.values
        val spoken = segments.filter { it.text.isNotEmpty() }
        return when {
            spoken.isEmpty() -> Take.NotUnderstood
            ended.partial || segments.any { it.failed } -> Take.Unavailable
            else -> Take.Understood(spoken.joinToString(" ") { it.text }, spoken.last().itemId, spoken.map { it.itemId })
        }
    }

    private fun finish(ended: OpenTake, result: Take) {
        ending.remove(ended)
        ended.result.complete(result)
    }

    private fun flush() {
        val open = connection ?: return
        val bridge = open.bridge ?: return
        val current = open.current
        val busy = current != null && (!current.done || (current.audio && !current.idle))
        if (open.requested || busy || open.hearing.isNotEmpty()) return
        val command = open.queue.removeFirstOrNull() ?: return
        syncContext(open)
        open.requested = true
        bridge.send(command)
    }

    /** The voice knows the conversation only through this snapshot, within the server's bounds. */
    private fun syncContext(open: Connection) {
        var budget = 64_000
        val lines = context().takeLast(100).asReversed().mapNotNull { line ->
            val content = line.content.take(minOf(32_000, budget))
            budget -= content.length
            content.takeIf { it.isNotEmpty() }?.let { Line(line.role, it) }
        }.asReversed()
        if (lines == open.sentContext) return
        open.sentContext = lines.toList()
        open.bridge?.send(Command.Context(open.sentContext))
    }

    private fun receive(open: Connection, event: JsonObject) {
        try {
            handle(open, event)
        } catch (_: IllegalArgumentException) {
            drop(BridgeFailed())
        } catch (_: NoSuchElementException) {
            drop(BridgeFailed())
        }
        flush()
    }

    private fun JsonObject.text(name: String): String = string(name) ?: throw NoSuchElementException(name)

    private fun JsonObject.child(name: String): JsonObject = getValue(name).jsonObject

    private fun handle(open: Connection, event: JsonObject) {
        val type = event.text("type")
        out.trySend(CallEvent.Received(type))
        when (type) {
            "bridge.error" -> if (event.isFatal()) drop(BridgeFailed()) else out.trySend(CallEvent.Warning)
            "bridge.pong" -> open.lastPong = clock.millis()
            "input_audio_buffer.speech_started" -> {
                val id = event.text("item_id")
                open.hearing += id
                take?.takeIf { !it.result.isCompleted }?.let {
                    it.segments[id] = Segment(id)
                    it.lastStart = clock.millis()
                }
                out.trySend(CallEvent.SegmentStarted(id))
            }
            "input_audio_buffer.speech_stopped" -> segment(event.text("item_id"))?.stopped = true
            "conversation.item.input_audio_transcription.completed",
            "conversation.item.input_audio_transcription.failed",
            -> {
                val id = event.text("item_id")
                val failed = type.endsWith("failed")
                val text = if (failed) "" else event.text("transcript").trim()
                open.hearing -= id
                if (text.isNotEmpty()) open.heard += id
                segment(id)?.let {
                    it.stopped = true
                    it.done = true
                    it.failed = failed
                    it.text = text
                }
                tick()
            }
            "response.created" -> {
                val response = event.child("response")
                val id = response.text("id")
                val metadata = response["metadata"] as? JsonObject
                val inputId = metadata?.string("input_item_id")
                val callId = metadata?.string("call_id")
                val ours = open.requested
                open.requested = false
                open.current = Response(inputId, callId).also { open.responses[id] = it }
                out.trySend(CallEvent.ResponseStarted(id, inputId, callId, ours))
            }
            "response.output_audio.delta" -> {
                val id = event.text("response_id")
                open.responses[id]?.let {
                    it.audio = true
                    it.idle = false
                }
                val pcm = Base64.getDecoder().decode(event.text("delta"))
                val index = event.long("content_index") ?: 0
                out.trySend(CallEvent.Audio(id, event.text("item_id"), index, pcm))
            }
            "response.output_audio_transcript.done" -> {
                val id = event.text("response_id")
                open.responses[id]?.spoke = true
                out.trySend(CallEvent.Said(id, event.text("item_id"), event.text("transcript")))
            }
            "response.output_item.done" -> item(open, event)
            "response.done" -> {
                val response = event.child("response")
                val id = response.text("id")
                val status = response.string("status").orEmpty()
                open.responses[id]?.let {
                    it.done = true
                    // A gesture alone answers nothing: the voice is asked to go on.
                    if (it.animation && !it.spoke && !it.delegated && status == "completed") {
                        open.queue.add(Command.AnimationRespond(id))
                    }
                }
                open.requested = false
                out.trySend(CallEvent.ResponseDone(id, status))
            }
        }
    }

    private fun item(open: Connection, event: JsonObject) {
        val item = event.child("item")
        if (item.string("type") != "function_call" || item.string("status") != "completed") return
        val responseId = event.text("response_id")
        val callId = item.text("call_id")
        val response = open.responses[responseId]
        if (item.text("name") == "play_animation") {
            response?.animation = true
            open.bridge?.send(Command.AnimationResult(callId, "unavailable"))
            return
        }
        val request = Json.parseToJsonElement(item.text("arguments")).jsonObject.text("request")
        response?.delegated = true
        open.functions += callId
        out.trySend(CallEvent.FunctionRequested(responseId, callId, response?.inputId, request))
    }

    private fun segment(itemId: String): Segment? =
        (ending + listOfNotNull(take)).firstNotNullOfOrNull { it.segments[itemId] }
}

