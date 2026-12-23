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

    /** [continues]: a gesture alone answered nothing, and another response is asked for the same input. */
    data class ResponseDone(val responseId: String, val status: String, val continues: Boolean = false) : CallEvent

    /** The voice delegates to the chat model. [Call.result] answers it. [itemId] is the input it comes from. */
    data class FunctionRequested(val responseId: String, val callId: String, val itemId: String?, val request: String) :
        CallEvent

    /** [Call.interrupt] cancelled this response: its sound is dropped from now on. */
    data class Interrupted(val responseId: String) : CallEvent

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
/** Sent at once when the voice stops: the voice then answers 0.5 to 2 s sooner than at the real pace. */
private const val SILENCE_BURST = (2_000L / SILENCE_BLOCK).toInt()
private const val QUIET = 700L
private const val NO_SPEECH = 1_500L
private const val TRANSCRIPTION = 15_000L
private const val PING = 10_000L
private const val PONG = 45_000L
/** For the whole opening, retries included. */
private const val OPENING = 25_000L
private val RETRIES = listOf(2_000L, 4_000L)
/** Refusals that another try would only get again. */
private val LASTING = setOf(Refusal.DISABLED, Refusal.NOT_ALLOWED, Refusal.MODEL, Refusal.SETUP)
private const val VOICE_BLOCK = 1_920 // 40 ms at 24 kHz
private const val MAX_HELD = 30 * 48_000
/** A `mute` older than this was not the first half of an interruption. */
private const val MUTE_THEN_START = 1_000L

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
        /** Voice that waits for the call to be ready, or for the takes before this one. */
        val held = ArrayDeque<ByteArray>()
        var heldBytes = 0
    }

    /** A segment that no take waits for: it still needs silence to end. */
    private class Late(val since: Long) {
        var stopped = false
        var silences = 0
    }

    private class Response(val id: String, val inputId: String?, val callId: String?, val status: Boolean) {
        var done = false
        var interrupted = false
        /** Samples received, per item and content index. */
        val sound = LinkedHashMap<Pair<String, Long>, Long>()
        /** Transcripts that have no final text yet. */
        val drafts = LinkedHashMap<String, String>()
        var audio = false
        var idle = false
        var spoke = false
        var animation = false
        var delegated = false
    }

    private class Muted(val responseId: String, val samples: Long, val at: Long)

    /** The state of one connection, dropped as a whole. */
    private inner class Connection {
        var bridge: Bridge? = null
        val jobs = mutableListOf<Job>()
        val late = mutableMapOf<String, Late>()
        val asked = mutableSetOf<String>()
        val hearing = mutableSetOf<String>()
        val heard = mutableSetOf<String>()
        val responses = mutableMapOf<String, Response>()
        val functions = mutableSetOf<String>()
        val queue = ArrayDeque<Command>()
        var requested = false
        var sent: Command? = null
        var cancelNext = false
        var muted: Muted? = null
        var current: Response? = null
        var sentContext = emptyList<Line>()
        var lastPing = 0L
        var lastPong = 0L
    }

    private val inbox = Channel<() -> Unit>(Channel.UNLIMITED)

    /** How many [CallEvent.Closed] were emitted. */
    @Volatile internal var closings = 0
        private set

    private val out = Channel<CallEvent>(Channel.UNLIMITED)
    val events: Flow<CallEvent> = out.receiveAsFlow()

    private var connection: Connection? = null
    private var take: OpenTake? = null
    private val ending = mutableListOf<OpenTake>()

    init {
        scope.launch {
            for (action in inbox) {
                try {
                    action()
                } catch (failure: Exception) {
                    // A broken state is not trusted: the call ends and whoever waits is answered.
                    drop(failure)
                }
            }
        }
    }

    private fun act(action: () -> Unit) {
        inbox.trySend(action)
    }

    /**
     * Gives [closings] as it is when the take starts: a [CallEvent.Closed] numbered up to it is about an
     * earlier call.
     */
    fun startTake(): Deferred<Int> {
        val before = CompletableDeferred<Int>()
        act {
            try {
                take?.takeIf { !it.ended }?.result?.complete(Take.Unavailable)
                take = OpenTake()
                if (connection == null) connect()
            } finally {
                before.complete(closings)
            }
        }
        return before
    }

    fun audio(pcm16k: ByteArray) {
        if (pcm16k.size % 2 != 0) return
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
            try {
                val open = take
                if (open == null || open.ended) {
                    result.complete(CompletableDeferred(Take.NotUnderstood))
                } else {
                    result.complete(open.result)
                    if (open.block.isNotEmpty() && !open.result.isCompleted) voice(open, open.block)
                    open.ended = true
                    if (!open.result.isCompleted) {
                        ending += open
                        release()
                        tick()
                    }
                }
            } finally {
                result.complete(CompletableDeferred(Take.Unavailable))
            }
        }
        return result.await().await()
    }

    /**
     * Asks the voice to answer a take, once no take is under way and no other response is.
     * False when the call that heard the take is gone: nothing will be answered.
     */
    suspend fun respond(take: Take.Understood): Boolean {
        val accepted = CompletableDeferred<Boolean>()
        act {
            try {
                val open = connection
                // An item of an earlier call is unknown to the server, which would end this one.
                if (open == null || take.lastItemId !in open.heard) return@act
                accepted.complete(true)
                if (!open.asked.add(take.lastItemId)) return@act
                // The newest reply hears every transcript: older unsent ones are redundant.
                open.queue.removeAll { it is Command.RespondInput }
                open.queue.addFirst(Command.RespondInput(take.lastItemId))
                flush()
            } finally {
                accepted.complete(false)
            }
        }
        return accepted.await()
    }

    /** Whether the call under way heard this item: a response can only be asked for then. */
    suspend fun knows(itemId: String): Boolean {
        val known = CompletableDeferred<Boolean>()
        act { known.complete(connection?.heard?.contains(itemId) == true) }
        return known.await()
    }

    /** Answers [CallEvent.FunctionRequested]. [status] is `completed`, `failed`, `cancelled` or `deferred`. */
    fun result(callId: String, status: String, answer: String, speak: Boolean = true) = act {
        val open = connection ?: return@act
        if (!open.functions.remove(callId)) return@act
        open.bridge?.send(Command.Result(callId, status, answer.take(100_000)))
        // What announced the work under way is out of date.
        open.queue.removeAll { it is Command.Status }
        if (speak) open.queue.add(Command.RespondResult(callId))
        flush()
    }

    /** The sound of a finished response was played, cut or ignored: the next one may be asked. */
    fun playbackIdle(responseId: String) = act {
        connection?.responses?.get(responseId)?.idle = true
        flush()
    }

    /** The sound was cut after [playedSamples] of this response: nothing is cancelled. */
    fun mute(responseId: String?, playedSamples: Long) = act {
        val open = connection ?: return@act
        // A second mute of the same response heard nothing more.
        val heard = open.muted?.takeIf { it.responseId == responseId }?.samples ?: playedSamples
        open.muted = responseId?.let { Muted(it, heard, clock.millis()) }
    }

    /**
     * Cancels the response under way, at `response.created` if it is still awaited, and drops its sound.
     * Right after a [mute], the server is also told how much of that response was heard.
     */
    fun interrupt() = act {
        val open = connection ?: return@act
        val bridge = open.bridge ?: return@act
        open.queue.removeAll {
            it is Command.Status || it is Command.AnimationRespond || it is Command.RespondResult
        }
        if (open.requested) open.cancelNext = true
        open.current?.takeIf { !it.done && !it.interrupted }?.let { cancel(bridge, it) }
        open.responses.values.forEach { it.idle = true }
        val muted = open.muted
        open.muted = null
        val heard = muted?.takeIf { clock.millis() - it.at <= MUTE_THEN_START }
        val response = open.responses[heard?.responseId]
        // An announcement of the state is never truncated.
        if (heard != null && response != null && !response.status) {
            var left = heard.samples.coerceAtLeast(0)
            response.sound.forEach { (item, samples) ->
                val played = minOf(left, samples)
                left -= played
                bridge.send(Command.Truncate(item.first, item.second, played * 1000 / 24_000))
            }
        }
        flush()
    }

    private fun cancel(bridge: Bridge, response: Response) {
        response.interrupted = true
        response.idle = true
        bridge.send(Command.Cancel(response.id))
        out.trySend(CallEvent.Interrupted(response.id))
    }

    /** Asks the voice to announce a state of the delegated work. */
    fun announce(status: String) = act {
        val open = connection ?: return@act
        if (Command.Status(status) !in open.queue) open.queue.add(Command.Status(status))
        flush()
    }

    /**
     * Throws the take away. While an earlier one, already sent, awaits its result, the voice of the new
     * one has not left: it is only forgotten, and the call stays. Else the call closes with it, since
     * the server has heard it, and the next call is new. True when the call was closed.
     */
    suspend fun discard(): Boolean {
        val closes = CompletableDeferred<Boolean>()
        act {
            val dropped = take
            val head = head()
            if (dropped == null || head == null || head === dropped || dropped.result.isCompleted) {
                closes.complete(true)
            } else {
                ending.remove(dropped)
                dropped.result.complete(Take.Unavailable)
                take = null
                closes.complete(false)
            }
        }
        if (!closes.await()) return false
        close()
        return true
    }

    suspend fun close() {
        val closed = CompletableDeferred<Unit>()
        act {
            try {
                take?.result?.complete(Take.Unavailable)
                take = null
                drop(null)
            } finally {
                closed.complete(Unit)
            }
        }
        closed.await()
    }

    private fun connect() {
        val opening = Connection()
        connection = opening
        opening.jobs += scope.launch {
            var failure: Throwable? = null
            var done = false
            withTimeoutOrNull(OPENING) {
                for (attempt in 0..RETRIES.size) {
                    if (attempt > 0) delay(RETRIES[attempt - 1])
                    val bridge = bridges()
                    var opened = false
                    try {
                        val ready = bridge.open(auth())
                        opened = true
                        done = true
                        act { if (connection === opening) ready(opening, bridge, ready) else scope.launch { bridge.close() } }
                        break
                    } catch (cancellation: CancellationException) {
                        throw cancellation
                    } catch (error: Exception) {
                        failure = error
                        val lasting = error is SessionExpired || error is SeveralModels || (error as? BridgeFailed)?.refusal in LASTING
                        if (lasting) break
                    } finally {
                        if (!opened) withContext(NonCancellable) { bridge.close() }
                    }
                }
            }
            if (!done) act { if (connection === opening) drop(failure ?: BridgeFailed(loss = Loss.TIMEOUT)) }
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
        release()
        tick()
    }

    /** The take whose voice is being sent: the oldest one without a result. */
    private fun head(): OpenTake? = ending.firstOrNull() ?: take?.takeIf { !it.result.isCompleted }

    /** A segment of no take is still open: the voice sent now would become part of it. */
    private fun lateOpen() = connection?.late?.values?.any { !it.stopped } == true

    private fun voice(of: OpenTake, block: ByteArray) {
        val bridge = connection?.bridge
        if (bridge != null && of === head() && !lateOpen()) {
            bridge.send(Command.Append(block))
        } else if (of.heldBytes + block.size <= MAX_HELD) {
            of.held.add(block)
            of.heldBytes += block.size
        } else {
            of.partial = true
        }
    }

    /** Sends what the head take holds. If it has ended, its delays start here. */
    private fun release() {
        val bridge = connection?.bridge ?: return
        if (lateOpen()) return
        val head = head() ?: return
        while (head.held.isNotEmpty()) bridge.send(Command.Append(head.held.removeFirst()))
        head.heldBytes = 0
        if (head.ended && head.since == null) head.since = clock.millis()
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
        // What a response still under way has said would be lost with it.
        open.responses.forEach { (id, response) -> if (!response.done) sayDrafts(id, response) }
        closings++
        out.trySend(CallEvent.Closed(cause))
    }

    private fun sayDrafts(responseId: String, response: Response) {
        response.drafts.forEach { (item, text) -> out.trySend(CallEvent.Said(responseId, item, text)) }
        response.drafts.clear()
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
        // Only the head has been sent: the takes behind it wait for its result.
        while (true) {
            val ended = ending.firstOrNull() ?: break
            val since = ended.since ?: break
            val elapsed = now - since
            val segments = ended.segments.values
            ended.silences = sendSilence(bridge, ended.silences, elapsed, segments.any { !it.stopped })
            val result = when {
                segments.isEmpty() -> Take.NotUnderstood.takeIf { elapsed >= NO_SPEECH }
                segments.any { !it.done } -> if (elapsed >= TRANSCRIPTION) return drop(BridgeFailed(loss = Loss.TIMEOUT)) else null
                elapsed >= MIN_SILENCE && now - maxOf(since, ended.lastStart) >= QUIET -> understood(ended)
                else -> null
            } ?: break
            finish(ended, result)
        }
        if (open.late.values.any { it.stopped && now - it.since >= TRANSCRIPTION }) return drop(BridgeFailed(loss = Loss.TIMEOUT))
        val late = open.late.values.firstOrNull { !it.stopped }
        if (late != null) {
            if (now - late.since >= MAX_SILENCE) return drop(BridgeFailed(loss = Loss.TIMEOUT))
            late.silences = sendSilence(bridge, late.silences, now - late.since, open = true)
        }
        flush()
    }

    /**
     * The server detects the end of speech in the audio it receives. The first 2 s of silence leave at
     * once, then, while a segment stays [open], the rest at the real pace, 3 s of silence at most.
     * Returns how many blocks have left, after [sent] of them, [elapsed] ms after the first ones.
     */
    private fun sendSilence(bridge: Bridge, sent: Int, elapsed: Long, open: Boolean): Int {
        var count = sent
        while (count < MAX_SILENCE / SILENCE_BLOCK && (count < SILENCE_BURST || open) &&
            elapsed >= (count - SILENCE_BURST + 1) * SILENCE_BLOCK
        ) {
            bridge.send(Command.Append(ByteArray((SILENCE_BLOCK * 48).toInt())))
            count++
        }
        return count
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
        release()
    }

    private fun flush() {
        val open = connection ?: return
        val bridge = open.bridge ?: return
        val current = open.current
        val busy = current != null && (!current.done || (current.audio && !current.idle))
        // Nothing is asked while a take is open or awaits its result.
        if (head() != null || open.requested || busy || open.hearing.isNotEmpty()) return
        val command = open.queue.removeFirstOrNull() ?: return
        syncContext(open)
        open.requested = true
        open.sent = command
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
            drop(BridgeFailed(loss = Loss.PROTOCOL))
        } catch (_: NoSuchElementException) {
            drop(BridgeFailed(loss = Loss.PROTOCOL))
        }
        flush()
    }

    private fun JsonObject.text(name: String): String = string(name) ?: throw NoSuchElementException(name)

    private fun JsonObject.child(name: String): JsonObject = getValue(name).jsonObject

    private fun handle(open: Connection, event: JsonObject) {
        val type = event.text("type")
        out.trySend(CallEvent.Received(type))
        when (type) {
            "bridge.error" -> if (event.isFatal()) {
                drop(BridgeFailed(refusal = refusalDuringCall(event.string("message").orEmpty())))
            } else {
                out.trySend(CallEvent.Warning)
            }
            "bridge.pong" -> open.lastPong = clock.millis()
            "input_audio_buffer.speech_started" -> {
                val id = event.text("item_id")
                open.hearing += id
                val head = head()
                // A take held behind a late segment has sent nothing that could be heard.
                if (head == null || lateOpen()) {
                    open.late[id] = Late(clock.millis())
                } else {
                    head.segments[id] = Segment(id)
                    head.lastStart = clock.millis()
                }
                out.trySend(CallEvent.SegmentStarted(id))
            }
            "input_audio_buffer.speech_stopped" -> {
                val id = event.text("item_id")
                open.late[id]?.stopped = true
                segment(id)?.stopped = true
                release()
            }
            "conversation.item.input_audio_transcription.completed",
            "conversation.item.input_audio_transcription.failed",
            -> {
                val id = event.text("item_id")
                val failed = type.endsWith("failed")
                val text = if (failed) "" else event.text("transcript").trim()
                open.hearing -= id
                open.late -= id
                release()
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
                val created = Response(id, inputId, callId, ours && open.sent is Command.Status)
                open.current = created
                open.responses[id] = created
                out.trySend(CallEvent.ResponseStarted(id, inputId, callId, ours))
                if (open.cancelNext) {
                    open.cancelNext = false
                    open.bridge?.let { cancel(it, created) }
                }
            }
            "response.output_audio.delta" -> {
                val id = event.text("response_id")
                val pcm = Base64.getDecoder().decode(event.text("delta"))
                val index = event.long("content_index") ?: 0
                val item = event.text("item_id")
                open.responses[id]?.let {
                    if (it.interrupted) return
                    it.audio = true
                    it.idle = false
                    it.sound[item to index] = (it.sound[item to index] ?: 0) + pcm.size / 2
                }
                out.trySend(CallEvent.Audio(id, item, index, pcm))
            }
            "response.output_audio_transcript.done" -> {
                val id = event.text("response_id")
                val item = event.text("item_id")
                open.responses[id]?.let {
                    it.spoke = true
                    it.drafts -= item
                }
                out.trySend(CallEvent.Said(id, item, event.text("transcript")))
            }
            "response.output_audio_transcript.delta" -> {
                // Only kept in case the response is cut: a partial event is no reason to end the call.
                val item = event.string("item_id")
                val delta = event.string("delta")
                val response = open.responses[event.string("response_id")]
                if (item != null && delta != null && response != null) {
                    response.drafts[item] = response.drafts[item].orEmpty() + delta
                }
            }
            "response.output_item.done" -> item(open, event)
            "response.done" -> {
                val response = event.child("response")
                val id = response.text("id")
                val status = response.string("status").orEmpty()
                var continues = false
                open.responses[id]?.let {
                    it.done = true
                    // A cut response may end without the final text of what it said.
                    sayDrafts(id, it)
                    // A gesture alone answers nothing: the voice is asked to go on.
                    if (it.animation && !it.spoke && !it.delegated && !it.interrupted && status == "completed") {
                        open.queue.add(Command.AnimationRespond(id))
                        continues = true
                    }
                }
                open.requested = false
                out.trySend(CallEvent.ResponseDone(id, status, continues))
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

