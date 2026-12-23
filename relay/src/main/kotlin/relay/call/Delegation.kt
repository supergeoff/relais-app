package relay.call

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import relay.account.ServerUnreachable
import relay.account.SessionExpired
import relay.account.string
import relay.link.Failure
import relay.webui.Added
import relay.webui.AnswerState
import relay.webui.Asked
import relay.webui.Busy
import relay.webui.Progress
import relay.webui.Unsupported
import relay.webui.WebUi
import relay.webui.answerState
import relay.webui.branch
import relay.webui.voiceContext

/** Where the voice is played. */
interface Speaker {
    /** Queues PCM 16 bit mono at 24 kHz. */
    fun play(pcm24k: ByteArray)

    /** Drops what is queued and not yet heard. */
    fun stop()

    /** Samples heard since the speaker was made: it never goes back. */
    fun playedSamples(): Long

    /** Emits each time the queue has been played to its end. */
    val idle: Flow<Unit>
}

/** What the badge is told about one take. No text shows in `toString`. */
sealed interface TurnEvent {
    /** The conversation exists, or its title changed. */
    class Current(val id: String, val title: String) : TurnEvent {
        override fun equals(other: Any?) = other is Current && other.id == id && other.title == title
        override fun hashCode() = id.hashCode()
        override fun toString() = "Current"
    }

    /** The voice of this take starts or stops being heard. */
    data class Spoken(val on: Boolean) : TurnEvent
    data object Working : TurnEvent
    data object Approval : TurnEvent
    class Answer(val text: String) : TurnEvent {
        override fun equals(other: Any?) = other is Answer && other.text == text
        override fun hashCode() = text.hashCode()
        override fun toString() = "Answer"
    }

    data class Failed(val failure: Failure) : TurnEvent
}

private const val NEW_TITLE = "New Chat"
private const val KEPT_TURNS = 20

private fun failureOf(error: Exception?) = when (error) {
    is SessionExpired -> Failure.SessionExpired
    is ServerUnreachable -> Failure.NoNetwork
    else -> Failure.ModelFailed
}

/**
 * Ties a [Call] to one conversation of Open WebUI at a time: it writes what is said, gives the delegated
 * requests to the chat model and plays the voice. One coroutine owns the state; a second one does the
 * writes, in their order. It is the only collector of [Call.events], which [onCall] then sees.
 */
class Conversation(
    scope: CoroutineScope,
    private val call: Call,
    private val web: WebUi,
    private val speaker: Speaker,
    private val model: suspend () -> String,
    private val newId: () -> String,
    chatId: String? = null,
    private val onCall: (CallEvent) -> Unit = {},
) {
    private class Thread(@Volatile var id: String?) {
        var title: String? = null
    }

    private class Turn(val take: Take.Understood, val thread: Thread) {
        val out = Channel<TurnEvent>(Channel.UNLIMITED)

        /** The question in the chat, null if it could not be written. */
        val written = CompletableDeferred<Added?>()
        var asked = false
        var muted = false
        var ended = false
        var titling = false
        var awaitingVoice = false

        /** The delegation, once the voice made one. */
        var callId: String? = null

        /** The message of the chat model. */
        var messageId: String? = null
        var follower: Job? = null

        /** The calls lost before this delegation: once one more is, its result can no longer be said. */
        var calls = 0

        /** A stop was asked and never confirmed: [WebUi] then reports the finished work as cancelled. */
        var stopUnconfirmed = false

        /** What the voice said about the delegated work, until its message exists. */
        val speech = mutableListOf<Voice>()
    }

    /** One response of the voice. */
    private class Voice(val id: String, val turn: Turn?, val delegatedWork: Boolean) {
        val texts = LinkedHashMap<String, String>()
        var delegated = false
        var done = false
        var silenced = false
        var interrupted = false

        /** [Speaker.playedSamples] when its sound started, while it is being heard. */
        var base: Long? = null
        var samples = 0L

        /** Its sound was played, cut or ignored. */
        var finished = false
        var writtenTo: Pair<String, String>? = null
    }

    private val own = CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext.job))
    private val inbox = Channel<() -> Unit>(Channel.UNLIMITED)
    private val writes = Channel<suspend () -> Unit>(Channel.UNLIMITED)

    @Volatile private var thread = Thread(chatId)
    @Volatile private var lines = emptyList<Line>()

    val chatId: String? get() = thread.id

    private val turns = mutableListOf<Turn>()
    private val voices = mutableMapOf<String, Voice>()
    private var playing: Voice? = null
    private var cut: Voice? = null
    private var lostCalls = 0
    private var working: Turn? = null
    private var delegation: Job? = null
    private var voiceModel = ""
    private var callUuid = ""

    init {
        own.launch { for (action in inbox) action() }
        own.launch {
            for (write in writes) {
                try {
                    write()
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (_: Exception) {
                    // Each write reports its own failure; a refresh that fails keeps the last lines.
                }
            }
        }
        own.launch { call.events.collect { event -> post { receive(event) } } }
        own.launch { speaker.idle.collect { post { playing?.takeIf { it.done }?.let(::finishPlayback) } } }
        refresh(thread)
    }

    private fun post(action: () -> Unit) {
        inbox.trySend(action)
    }

    private suspend fun <T> state(action: () -> T): T {
        val result = CompletableDeferred<T>()
        post { result.complete(action()) }
        return result.await()
    }

    /** The last known extract of the conversation, for the voice. */
    fun context(): List<Line> = lines

    /** Leaves for another conversation, or a new one with null. The call closes; works go on. */
    suspend fun select(chatId: String?) {
        state { stopVoices(cancel = true) }
        call.close()
        state {
            thread = Thread(chatId)
            lines = emptyList()
            refresh(thread)
        }
    }

    suspend fun take(take: Take.Understood): Flow<TurnEvent> = state {
        // A take that the voice never began to answer is given up: its question stays in the chat.
        turns.filter { old -> !old.ended && old.asked && old.callId == null && voices.values.none { it.turn === old } }
            .forEach(::end)
        cut = null
        val turn = Turn(take, thread)
        turns += turn
        while (turns.size > KEPT_TURNS && turns.first().ended) turns.removeAt(0)
        writes.trySend { ask(turn) }
        turn.out.receiveAsFlow()
    }

    /** The sound stops. Nothing is cancelled: the answer is still written and shown. */
    fun mute() = post {
        val voice = playing ?: voices.values.lastOrNull { !it.done }
        val played = voice?.base?.let { speaker.playedSamples() - it } ?: 0
        call.mute(voice?.id, played)
        cut = playing
        stopVoices(cancel = false)
    }

    /** A new take starts: the voice of the earlier ones is cancelled. Their delegated work goes on. */
    fun interrupt() = post { stopVoices(cancel = true) }

    suspend fun close() {
        state { stopVoices(cancel = true) }
        call.close()
        state {
            turns.forEach { it.out.close() }
        }
        own.coroutineContext.job.cancel()
    }

    private fun stopVoices(cancel: Boolean) {
        val heard = playing ?: cut
        turns.forEach {
            it.muted = true
            it.awaitingVoice = false
        }
        silence()
        if (cancel) {
            heard?.let(::markInterrupted)
            call.interrupt()
        }
        turns.forEach(::settle)
    }

    private fun silence() {
        playing?.let {
            speaker.stop()
            stopHearing(it)
        }
        voices.values.toList().forEach {
            it.silenced = true
            if (it.done) finishPlayback(it)
        }
    }

    private fun stopHearing(voice: Voice) {
        if (playing === voice) playing = null
        if (voice.base != null) {
            voice.base = null
            voice.turn?.let { emit(it, TurnEvent.Spoken(false)) }
        }
    }

    private fun finishPlayback(voice: Voice) {
        if (voice.finished) return
        voice.finished = true
        call.playbackIdle(voice.id)
        stopHearing(voice)
        voice.turn?.let(::settle)
    }

    private fun emit(turn: Turn, event: TurnEvent) {
        turn.out.trySend(event)
    }

    private fun end(turn: Turn, last: TurnEvent? = null) {
        if (turn.ended) return
        turn.ended = true
        last?.let { emit(turn, it) }
        settle(turn)
    }

    private fun fail(turn: Turn, failure: Failure) = end(turn, TurnEvent.Failed(failure))

    /** The flow closes once nothing more can come. */
    private fun settle(turn: Turn) {
        if (turn.ended && !turn.titling && !turn.awaitingVoice && voices.values.none { it.turn === turn && !it.finished }) {
            turn.out.close()
        }
    }

    /** Writes the question, then asks the voice. */
    private suspend fun ask(turn: Turn) {
        val meta = buildJsonObject {
            put("call_id", state { callUuid })
            put("input_item_id", turn.take.lastItemId)
            put("model", state { voiceModel })
        }
        val added = try {
            val chatId = turn.thread.id
            if (chatId == null) {
                val chatModel = model()
                web.create(turn.take.text, meta, chatModel).also { added ->
                    state {
                        turn.thread.id = added.chatId
                        turn.thread.title = NEW_TITLE
                        turn.titling = true
                        emit(turn, TurnEvent.Current(added.chatId, NEW_TITLE))
                    }
                    own.launch { title(turn, added.chatId, chatModel) }
                }
            } else {
                Added(chatId, web.addMessage(chatId, "user", turn.take.text, meta))
            }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (error: Exception) {
            turn.written.complete(null)
            post { fail(turn, failureOf(error)) }
            return
        }
        turn.written.complete(added)
        readBack(turn.thread)
        state { turn.asked = true }
        if (!call.respond(turn.take)) post { fail(turn, Failure.VoiceUnavailable) }
    }

    /** In the background: the answer never waits for it, and its failure changes nothing. */
    private suspend fun title(turn: Turn, chatId: String, chatModel: String) {
        try {
            web.title(chatId, chatModel, turn.take.text)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: Exception) {
        }
        writes.trySend {
            try {
                readBack(turn.thread, turn)
            } finally {
                post {
                    turn.titling = false
                    settle(turn)
                }
            }
        }
    }

    private fun refresh(of: Thread) {
        writes.trySend { readBack(of) }
    }

    /** Reads the chat again, for what the voice knows of it and for its title. */
    private suspend fun readBack(of: Thread, tell: Turn? = null) {
        val id = of.id ?: return
        val chat = web.chat(id)
        state {
            if (of === thread) lines = voiceContext(branch(chat))
            val title = chat.string("title") ?: return@state
            if (title == of.title) return@state
            val known = of.title != null
            of.title = title
            val turn = tell ?: turns.lastOrNull { it.thread === of }
            if (known && turn != null) emit(turn, TurnEvent.Current(id, title))
        }
    }

    private fun receive(event: CallEvent) {
        onCall(event)
        when (event) {
            is CallEvent.Opened -> {
                voiceModel = event.model
                callUuid = newId()
                refresh(thread)
            }
            is CallEvent.ResponseStarted -> started(event)
            is CallEvent.Audio -> voices[event.responseId]?.let { play(it, event.pcm) }
            is CallEvent.Said -> voices[event.responseId]?.let { it.texts[event.itemId] = event.text }
            is CallEvent.Interrupted -> voices[event.responseId]?.let {
                it.silenced = true
                if (playing === it) {
                    speaker.stop()
                    stopHearing(it)
                }
                markInterrupted(it)
            }
            is CallEvent.FunctionRequested -> requested(event)
            is CallEvent.ResponseDone -> voices[event.responseId]?.let { done(it, event) }
            is CallEvent.Closed -> closed(event.cause)
            is CallEvent.Received, is CallEvent.SegmentStarted, CallEvent.Warning -> Unit
        }
    }

    private fun started(event: CallEvent.ResponseStarted) {
        val byCall = event.callId?.let { id -> turns.lastOrNull { it.callId == id } }
        val byItem = event.itemId?.let { id -> turns.lastOrNull { it.take.lastItemId == id } }
        // Without anything to answer, it is the announcement of the work under way.
        val turn = byCall ?: byItem ?: working?.takeIf { event.requested }
        val aboutWork = byCall != null || (byItem == null && turn != null)
        if (byCall != null) byCall.awaitingVoice = false
        voices[event.responseId] = Voice(event.responseId, turn, aboutWork)
    }

    private fun play(voice: Voice, pcm: ByteArray) {
        if (voice.silenced || voice.turn?.muted == true) return
        if (voice.base == null) {
            playing?.let(::stopHearing)
            voice.base = speaker.playedSamples()
            voice.samples = 0
            voice.finished = false
            playing = voice
            voice.turn?.let { emit(it, TurnEvent.Spoken(true)) }
        }
        voice.samples += pcm.size / 2
        speaker.play(pcm)
    }

    private fun done(voice: Voice, event: CallEvent.ResponseDone) {
        voice.done = true
        val base = voice.base
        if (base == null || speaker.playedSamples() - base >= voice.samples) finishPlayback(voice)
        refresh(thread)
        val turn = voice.turn ?: return
        when {
            voice.delegatedWork || voice.delegated -> {
                turn.speech += voice
                saveSpeech(turn)
            }
            !event.continues -> reply(turn, voice, event.status)
        }
        settle(turn)
    }

    /** The voice answered by itself: what it said becomes the message of the assistant. */
    private fun reply(turn: Turn, voice: Voice, status: String) {
        val text = voice.texts.values.joinToString("\n")
        if (text.isBlank()) {
            if (!voice.interrupted) fail(turn, Failure.VoiceUnavailable)
            return
        }
        // Decided now: nothing more will be said about this take.
        val completed = status == "completed" || voice.interrupted || voice.silenced
        writeReply(turn, voice) { error ->
            when {
                error != null -> fail(turn, failureOf(error))
                completed -> end(turn, TurnEvent.Answer(text))
                else -> fail(turn, Failure.VoiceUnavailable)
            }
        }
    }

    private fun speechOf(voice: Voice, interrupted: Boolean, callId: String?): JsonObject = buildJsonObject {
        put("call_id", callUuid)
        put("input_item_id", voice.turn?.take?.lastItemId)
        put("model", voiceModel)
        callId?.let { put("function_call_id", it) }
        putJsonArray("speech") {
            voice.texts.forEach { (item, text) ->
                addJsonObject {
                    put("item_id", item)
                    put("transcript", text)
                    put("response_id", voice.id)
                    put("model", voiceModel)
                    put("interrupted", interrupted)
                }
            }
        }
    }

    private fun writeReply(turn: Turn, voice: Voice, then: (Exception?) -> Unit) {
        val meta = speechOf(voice, voice.interrupted, null)
        val text = voice.texts.values.joinToString("\n")
        writes.trySend {
            val added = turn.written.await() ?: return@trySend
            try {
                val id = web.addMessage(added.chatId, "assistant", text, meta, added.messageId)
                state {
                    voice.writtenTo = added.chatId to id
                    // It may have been cut while being written.
                    if (voice.interrupted) rewrite(voice)
                }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (error: Exception) {
                post { then(error) }
                return@trySend
            }
            post { then(null) }
            readBack(turn.thread)
        }
    }

    private fun markInterrupted(voice: Voice) {
        if (voice.interrupted) return
        voice.interrupted = true
        rewrite(voice)
    }

    private fun rewrite(voice: Voice) {
        val (chatId, messageId) = voice.writtenTo ?: return
        val meta = speechOf(voice, true, voice.turn?.callId)
        writes.trySend { web.saveVoice(chatId, messageId, meta) }
    }

    /** Adds what was said about the work to the message of the chat model. */
    private fun saveSpeech(turn: Turn) {
        val chatId = turn.thread.id ?: return
        val messageId = turn.messageId ?: return
        turn.speech.forEach { voice ->
            if (voice.texts.isEmpty()) return@forEach
            voice.writtenTo = chatId to messageId
            val meta = speechOf(voice, voice.interrupted, turn.callId)
            writes.trySend { web.saveVoice(chatId, messageId, meta) }
        }
        turn.speech.clear()
    }

    private fun requested(event: CallEvent.FunctionRequested) {
        val voice = voices[event.responseId]
        voice?.delegated = true
        val turn = event.itemId?.let { id -> turns.lastOrNull { it.take.lastItemId == id } }
        if (turn == null) {
            call.result(event.callId, "failed", "This request matches no spoken input.", speak = false)
            return
        }
        if (turn.callId != null) {
            call.result(event.callId, "cancelled", "This input has already been delegated.", speak = false)
            return
        }
        turn.callId = event.callId
        turn.calls = lostCalls
        val previous = working?.takeIf { it.thread === turn.thread && !it.ended }
        working = turn
        call.dropUnspokenResults()
        val before = delegation
        delegation = own.launch {
            before?.join()
            delegate(turn, previous)
        }
    }

    /** Stops the work that this request replaces, then submits the words of the take, not the voice's. */
    private suspend fun delegate(turn: Turn, previous: Turn?) {
        try {
            val added = turn.written.await() ?: return
            if (previous != null && !stop(previous, added.chatId)) {
                give(turn, "failed", "The previous request could not be stopped. Nothing was submitted.", Failure.ModelFailed)
                return
            }
            // The request must find the earlier spoken replies in the chat.
            val written = CompletableDeferred<Unit>()
            writes.trySend { written.complete(Unit) }
            written.await()
            state { emit(turn, TurnEvent.Working) }
            when (val result = web.ask(added.chatId, added.messageId)) {
                Busy -> give(
                    turn,
                    "deferred",
                    "Another answer is in progress in this chat. Nothing was submitted.",
                    Failure.ModelFailed,
                )
                Unsupported -> give(
                    turn,
                    "failed",
                    "This chat answers with several models. Nothing was submitted.",
                    Failure.ModelFailed,
                )
                is Asked -> state {
                    turn.messageId = result.messageId
                    saveSpeech(turn)
                    turn.follower = own.launch { follow(turn, added.chatId, result.messageId) }
                }
            }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (error: Exception) {
            give(turn, "failed", "The backend request did not complete successfully.", failureOf(error))
        }
    }

    /** False when the stop is not confirmed: the old work is then followed again. */
    private suspend fun stop(previous: Turn, chatId: String): Boolean {
        val follower = state { previous.follower.takeUnless { previous.ended } } ?: return true
        follower.cancel()
        follower.join()
        if (!web.cancel(chatId)) {
            state {
                previous.stopUnconfirmed = true
                val messageId = previous.messageId ?: return@state
                previous.follower = own.launch { follow(previous, chatId, messageId) }
                working = previous
            }
            return false
        }
        state {
            call.result(previous.callId!!, "cancelled", "Superseded by a new request.", speak = false)
            val messageId = previous.messageId!!
            writes.trySend { web.saveVoice(chatId, messageId, buildJsonObject { put("superseded", true) }) }
            end(previous)
        }
        return true
    }

    /** Ends a delegated request that brought no answer, and lets the voice say so. */
    private suspend fun give(turn: Turn, status: String, told: String, failure: Failure) = state {
        finish(turn, status, told, TurnEvent.Failed(failure))
    }

    private fun finish(turn: Turn, status: String, told: String, last: TurnEvent) {
        if (turn.ended) return
        if (working === turn) working = null
        val speak = !turn.muted && turn.calls == lostCalls
        turn.awaitingVoice = speak
        call.result(turn.callId!!, status, told, speak)
        end(turn, last)
    }

    private suspend fun follow(turn: Turn, chatId: String, messageId: String) {
        val failed = "The backend request did not complete successfully."
        try {
            var approval = false
            web.follow(chatId, messageId).collect { seen ->
                var progress = seen
                if (seen.state == AnswerState.Cancelled && state { turn.stopUnconfirmed }) {
                    // The stop never happened: the message itself says whether it was.
                    val message = branch(web.chat(chatId), messageId).lastOrNull()
                    progress = Progress(seen.text, answerState(message))
                }
                state {
                    val waiting = progress.state == AnswerState.Approval
                    if (waiting && !approval) {
                        emit(turn, TurnEvent.Approval)
                        if (!turn.muted) call.announce("approval")
                    }
                    approval = waiting
                    when (progress.state) {
                        AnswerState.Completed ->
                            finish(turn, "completed", progress.text, TurnEvent.Answer(progress.text))
                        AnswerState.Failed -> finish(turn, "failed", failed, TurnEvent.Failed(Failure.ModelFailed))
                        AnswerState.Cancelled -> finish(turn, "cancelled", failed, TurnEvent.Failed(Failure.ModelFailed))
                        AnswerState.Working, AnswerState.Approval -> Unit
                    }
                }
            }
            refresh(turn.thread)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (error: Exception) {
            give(turn, "failed", failed, failureOf(error))
        }
    }

    /** The call is gone with its responses. The delegated works go on, without voice. */
    private fun closed(cause: Throwable?) {
        val open = voices.values.toList()
        silence()
        lostCalls++
        turns.forEach { it.awaitingVoice = false }
        open.filter { !it.done && !it.delegatedWork && !it.delegated }.forEach { voice ->
            val turn = voice.turn ?: return@forEach
            voice.interrupted = true
            if (voice.texts.isNotEmpty()) writeReply(turn, voice) {}
        }
        voices.clear()
        val failure = if (cause is SessionExpired) Failure.SessionExpired else Failure.VoiceUnavailable
        turns.filter { it.asked && it.callId == null && !it.ended }.forEach { fail(it, failure) }
        turns.forEach(::settle)
    }
}
