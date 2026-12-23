package relay

import java.io.ByteArrayOutputStream
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import relay.account.ServerUnreachable
import relay.account.SessionExpired
import relay.account.string
import relay.call.BridgeFailed
import relay.call.Call
import relay.call.CallEvent
import relay.call.Conversation
import relay.call.Speaker
import relay.call.Take
import relay.call.TurnEvent
import relay.link.Failure
import relay.link.FromPhone
import relay.link.Message
import relay.link.ToPhone
import relay.webui.WebUi
import relay.webui.branch
import relay.webui.visibleText
import relay.link.Conversation as Listed

/** The call of the badge and the conversation tied to it. */
class Talk(val call: Call, val conversation: Conversation)

private val TICK = 500.milliseconds
private val LOST_GRACE = 10.seconds
private val CONVERSATION_KEPT = 600.seconds
private val PAIRING = 5.seconds
private val RENEWAL_MARGIN = 180.seconds
/** The cause of a lost call reaches the phone just after the take that it ended. */
private val CAUSE_DELAY = 200.milliseconds
/** 5 minutes of PCM 16 bit mono at 24 kHz. */
private const val MEMORY = 5 * 60 * 48_000

/**
 * The speaker that the conversation sees. In discreet mode the voice counts as heard without being
 * played. It keeps the sound of the last response, for `replay`.
 */
private class Sound(private val real: Speaker) : Speaker {
    var discreet = false
        private set
    private var handed = 0L
    private var skipped = 0L
    private var responseId: String? = null
    private var memory = ByteArrayOutputStream()
    override val idle = MutableSharedFlow<Unit>(extraBufferCapacity = 64)

    @Synchronized
    override fun play(pcm24k: ByteArray) {
        handed += pcm24k.size / 2
        if (discreet) {
            skipped += pcm24k.size / 2
            idle.tryEmit(Unit)
        } else {
            real.play(pcm24k)
        }
    }

    @Synchronized
    override fun stop() {
        real.stop()
        handed = playedSamples()
    }

    @Synchronized
    override fun playedSamples() = real.playedSamples() + skipped

    /** What waits to be heard counts as heard at once. */
    @Synchronized
    fun setDiscreet(on: Boolean) {
        if (on && !discreet) {
            real.stop()
            skipped = maxOf(skipped, handed - real.playedSamples())
            idle.tryEmit(Unit)
        }
        discreet = on
    }

    /** True when it is the first sound in memory. */
    @Synchronized
    fun record(id: String, pcm: ByteArray): Boolean {
        val empty = memory.size() == 0
        if (id != responseId) {
            responseId = id
            memory = ByteArrayOutputStream()
        }
        memory.write(pcm, 0, minOf(pcm.size, MEMORY - memory.size()))
        return empty
    }

    @Synchronized
    fun forget() {
        responseId = null
        memory = ByteArrayOutputStream()
    }

    @Synchronized
    fun remembers() = memory.size() > 0

    /** Plays the memory, even in discreet mode. Returns [playedSamples] at its end. */
    @Synchronized
    fun replay(): Long {
        val pcm = memory.toByteArray()
        handed += pcm.size / 2
        real.play(pcm)
        return handed
    }
}

/**
 * What the badge sees: its turns, the current conversation, the delays and the failures. It has the
 * rules of the fictitious phone. One coroutine owns the state: every method goes through its queue.
 * [open] makes the call and its conversation, with the speaker and the listener that the phone gives.
 * [accessEnds] is when the access of the open call expires.
 */
class Phone(
    scope: CoroutineScope,
    open: (Speaker, (CallEvent) -> Unit) -> Talk,
    private val web: WebUi,
    private val speaker: Speaker,
    private val clock: Clock,
    private val zone: ZoneId,
    private val name: String,
    private val idleAfter: Duration = 20.seconds,
    private val accessEnds: () -> Instant? = { null },
) {
    private class Turn(val number: UInt, val choice: Int) {
        var muted = false
        /** Discarded, or of a badge that restarted: nothing of it is said any more. */
        var dropped = false
        var done = false
        var approval = false
        /** The conversation has the take. */
        var given = false
    }

    private val own = CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext.job))
    private val inbox = Channel<suspend () -> Unit>(Channel.UNLIMITED)
    private val out = Channel<FromPhone>(Channel.UNLIMITED)
    val messages: Flow<FromPhone> = out.receiveAsFlow()

    private val sound = Sound(speaker)
    private val talk = open(sound, ::onCall)
    private val call = talk.call
    private val conversation = talk.conversation

    private var session: String? = null
    private var linked = false
    /** When the link was lost, while it is. */
    private var lostAt: Instant? = null
    private var expired = false
    /** The `answer` or `failed` of the last turn sent, that the badge missed. */
    private var missed: FromPhone? = null

    private val turns = mutableListOf<Turn>()
    private var lastStart = 0u
    private var lastSent = 0u
    private var listening = false
    /** Counts the choices of a conversation. */
    private var choice = 0

    private var currentId: String? = null
    private var title = NEW_CONVERSATION
    private var list = emptyList<Listed>()
    private var shown = emptyList<Message>()
    private var reads = 0
    private var usedAt: Instant? = null

    private var callOpen = false
    /** The server said it was ready. */
    private var opened = false
    private var renewed = false
    private var closeFailure: Failure? = null
    private var activeAt = Instant.MIN

    /** The turn whose voice is being said, and what the badge was last told. */
    private var voice: UInt? = null
    private var told: UInt? = null
    /** [Speaker.playedSamples] at the end of the replay under way. */
    private var replayEnd: Long? = null
    private var answered: UInt? = null
    private var toldReplay = false

    private var pairingUntil: Instant? = null
    private var code: UInt? = null
    private var codeShown = false

    init {
        own.launch {
            for (action in inbox) {
                try {
                    action()
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (error: Exception) {
                    broken(error)
                }
            }
        }
        own.launch { speaker.idle.collect { post { heardAll() } } }
        own.launch {
            while (true) {
                delay(TICK)
                post { tick() }
            }
        }
    }

    private fun post(action: suspend () -> Unit) {
        inbox.trySend(action)
    }

    /** The badge is there. The same [sessionId] within 10 s goes on, any other one is a restarted badge. */
    fun connected(sessionId: String) = post {
        val now = clock.instant()
        val resumed = sessionId == session && (linked || !longSince(lostAt, LOST_GRACE))
        if (!resumed && session != null) restart()
        session = sessionId
        linked = true
        lostAt = null
        expired = false
        if (usedAt == null) usedAt = now
        leaveIfOld()
        send(FromPhone.Link(true))
        sendData()
        send(FromPhone.Messages(shown))
        // The real state of the voice, whatever the badge believes.
        told?.takeIf { it != voice }?.let { send(FromPhone.Speaking(it, false)) }
        told = null
        syncVoice()
        missed?.let(::send)
        missed = null
        if (pairingUntil != null) {
            send(FromPhone.PairingCode(code))
        } else if (codeShown) {
            send(FromPhone.PairingCode(null))
        }
        codeShown = pairingUntil != null
        refresh()
    }

    /** The link is gone. The call lives 10 s more. */
    fun lost() = post {
        if (linked) {
            linked = false
            lostAt = clock.instant()
        }
    }

    fun receive(message: ToPhone) = post {
        when (message) {
            is ToPhone.Start -> start(message.turn)
            is ToPhone.Send -> endTake(message.turn)
            is ToPhone.Discard -> discard(message.turn)
            is ToPhone.Mute -> mute(message.turn)
            ToPhone.Replay -> replay()
            is ToPhone.Select -> select(message.id)
            ToPhone.NewConversation -> select(null)
            ToPhone.AskMessages -> send(FromPhone.Messages(shown))
            ToPhone.ForgetPhone -> forget()
            is ToPhone.Output -> output(!message.ear && !message.speaker)
            // The local server answers it.
            is ToPhone.Hello -> Unit
        }
    }

    /** The voice of the microphone, PCM 16 bit mono at 16 kHz. */
    fun audio(turn: Int, pcm16k: ByteArray) {
        val copy = pcm16k.copyOf()
        post { if (listening && turn.toUInt() == lastStart) call.audio(copy) }
    }

    private fun send(message: FromPhone) {
        if (linked) out.trySend(message)
    }

    private fun sendData() {
        toldReplay = canReplay()
        send(FromPhone.Phone(name, toldReplay))
        send(FromPhone.Current(currentId, title))
        send(FromPhone.Conversations(list))
    }

    private fun canReplay() = sound.discreet && sound.remembers()

    private fun syncPhone() {
        if (canReplay() != toldReplay) {
            toldReplay = canReplay()
            send(FromPhone.Phone(name, toldReplay))
        }
    }

    private fun syncVoice() {
        if (!linked || voice == told) return
        told?.let { send(FromPhone.Speaking(it, false)) }
        voice?.let { send(FromPhone.Speaking(it, true)) }
        told = voice
    }

    private fun longSince(since: Instant?, time: Duration) =
        since != null && clock.millis() - since.toEpochMilli() >= time.inWholeMilliseconds

    private fun turn(number: UInt) = turns.lastOrNull { it.number == number && !it.dropped }

    private fun stopReplay() {
        if (replayEnd == null) return
        replayEnd = null
        voice = null
        sound.stop()
        syncVoice()
    }

    private suspend fun start(number: UInt) {
        if (number == lastStart) return
        stopReplay()
        lastStart = number
        listening = true
        callOpen = true
        missed = null
        closeFailure = null
        activeAt = clock.instant()
        voice = null
        syncVoice()
        turns.forEach { it.muted = true }
        conversation.interrupt()
        call.startTake()
    }

    private fun endTake(number: UInt) {
        if (!listening || number != lastStart) return
        listening = false
        lastSent = number
        activeAt = clock.instant()
        turns.removeAll { (it.done || it.dropped) && !it.given }
        val turn = Turn(number, choice)
        turns += turn
        // Started at once: the call must end this take before a following `start` opens another one.
        own.launch(start = CoroutineStart.UNDISPATCHED) {
            val take = try {
                call.endTake().also { if (it == Take.Unavailable) delay(CAUSE_DELAY) }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (error: Exception) {
                post { throw error }
                return@launch
            }
            post { taken(turn, take) }
        }
    }

    private suspend fun taken(turn: Turn, take: Take) {
        if (turn.dropped) return
        when (take) {
            is Take.Understood -> understood(turn, take)
            Take.NotUnderstood -> finish(turn, FromPhone.Failed(turn.number, Failure.NotUnderstood))
            Take.Unavailable ->
                finish(turn, FromPhone.Failed(turn.number, closeFailure ?: Failure.VoiceUnavailable))
        }
    }

    private suspend fun understood(turn: Turn, take: Take.Understood) {
        usedAt = clock.instant()
        send(FromPhone.Understood(turn.number, shorten(take.text, TEXT_LIMIT).first))
        val events = conversation.take(take)
        turn.given = true
        // Muted before it was understood, or already followed by another take.
        if (turn.muted || turn.number != lastStart) conversation.mute()
        own.launch {
            events.collect { event -> post { happened(turn, event) } }
            post {
                // A report that ends without an outcome: the badge must not wait for the last turn sent.
                if (!turn.done && !turn.dropped && !turn.approval && turn.number == lastSent && turn.choice == choice) {
                    finish(turn, FromPhone.Failed(turn.number, Failure.ModelFailed))
                }
                turn.done = true
                turns.remove(turn)
                refresh()
            }
        }
    }

    private fun happened(turn: Turn, event: TurnEvent) {
        if (turn.dropped) return
        val here = turn.choice == choice
        // The `else` lets an outcome added to TurnEvent, such as a replaced take, end by the report alone.
        @Suppress("REDUNDANT_ELSE_IN_WHEN")
        when (event) {
            is TurnEvent.Current -> if (here) {
                currentId = event.id
                title = titled(event.title)
                send(FromPhone.Current(currentId, title))
                refresh()
            }
            is TurnEvent.Spoken -> {
                if (event.on) {
                    if (here && !turn.muted && !sound.discreet) {
                        stopReplay()
                        voice = turn.number
                    }
                } else if (voice == turn.number && replayEnd == null) {
                    voice = null
                    activeAt = clock.instant()
                }
                syncVoice()
            }
            TurnEvent.Working -> turn.approval = false
            TurnEvent.Approval -> {
                turn.approval = true
                if (here) send(FromPhone.Approval(turn.number))
            }
            is TurnEvent.Answer -> {
                turn.done = true
                activeAt = clock.instant()
                if (here) {
                    usedAt = activeAt
                    answered = turn.number
                    val (text, cut) = shorten(plain(event.text), TEXT_LIMIT)
                    deliver(turn, FromPhone.Answer(turn.number, text, cut))
                }
                refresh()
            }
            is TurnEvent.Failed -> {
                finish(turn, FromPhone.Failed(turn.number, event.failure))
                refresh()
            }
            // The end of the report says the rest.
            else -> Unit
        }
    }

    private fun finish(turn: Turn, last: FromPhone) {
        turn.done = true
        activeAt = clock.instant()
        deliver(turn, last)
    }

    /** `answer` or `failed`: kept for the return of the badge when it is the last turn sent. */
    private fun deliver(turn: Turn, last: FromPhone) {
        if (linked) send(last) else if (turn.number == lastSent) missed = last
    }

    private suspend fun discard(number: UInt) {
        val turn = turn(number)
        turn?.dropped = true
        if (number != lastStart) return
        missed = null
        // A turn that was never sent, nor known, has nothing but the open microphone.
        if (!listening && turn == null) return
        listening = false
        call.discard()
        closeCall()
    }

    private fun closeCall() {
        if (!callOpen) return
        callOpen = false
        send(FromPhone.CallClosed(lastStart))
    }

    private fun mute(number: UInt) {
        activeAt = clock.instant()
        if (voice == number) stopReplay()
        turn(number)?.muted = true
        if (voice == number || number == lastStart) conversation.mute()
        if (voice == number) voice = null
        syncVoice()
    }

    private fun replay() {
        val number = answered ?: return
        if (!canReplay() || voice != null || listening) return
        activeAt = clock.instant()
        voice = number
        replayEnd = sound.replay()
        syncVoice()
    }

    private fun heardAll() {
        sound.idle.tryEmit(Unit)
        val end = replayEnd ?: return
        if (sound.playedSamples() < end) return
        replayEnd = null
        voice = null
        activeAt = clock.instant()
        syncVoice()
    }

    private fun output(discreet: Boolean) {
        if (discreet && !sound.discreet) {
            replayEnd = null
            voice = null
            activeAt = clock.instant()
            syncVoice()
        }
        sound.setDiscreet(discreet)
        toldReplay = canReplay()
        send(FromPhone.Phone(name, toldReplay))
    }

    /** The badge leaves the conversation: what is under way is only written. */
    private fun leave() {
        stopReplay()
        voice = null
        syncVoice()
        choice++
        listening = false
        // A take that no conversation has yet is lost with the call.
        turns.filter { !it.given }.forEach { it.dropped = true }
        answered = null
        sound.forget()
        shown = emptyList()
        syncPhone()
    }

    private suspend fun select(id: String?) {
        leave()
        currentId = id
        title = list.firstOrNull { it.id == id }?.title ?: NEW_CONVERSATION
        if (id != null) usedAt = clock.instant()
        send(FromPhone.Current(currentId, title))
        if (id == null) send(FromPhone.Messages(shown))
        conversation.select(id)
        closeCall()
        refresh()
    }

    /** Leaves a conversation unused for too long. The badge can only be told while linked. */
    private suspend fun leaveIfOld() {
        if (!linked || callOpen || currentId == null || !longSince(usedAt, CONVERSATION_KEPT)) return
        if (turns.any { it.choice == choice && !it.done && !it.approval && !it.dropped }) return
        leave()
        currentId = null
        title = NEW_CONVERSATION
        send(FromPhone.Current(null, title))
        send(FromPhone.Messages(shown))
        conversation.select(null)
    }

    private suspend fun forget() {
        leave()
        turns.forEach { it.dropped = true }
        conversation.interrupt()
        call.close()
        callOpen = false
        // Any six digits do: nothing is really paired.
        code = (100_000 + Math.floorMod(clock.millis() * 7_919, 900_000L)).toUInt()
        send(FromPhone.PairingCode(code))
        codeShown = linked
        pairingUntil = clock.instant().plusMillis(PAIRING.inWholeMilliseconds)
    }

    /** The badge restarted: turn numbers start again at 1, and nothing of before must reach it. */
    private suspend fun restart() {
        leave()
        turns.forEach { it.dropped = true }
        lastStart = 0u
        lastSent = 0u
        told = null
        missed = null
        codeShown = false
        conversation.interrupt()
        call.close()
        callOpen = false
    }

    private suspend fun tick() {
        val now = clock.instant()
        if (!linked && !expired && longSince(lostAt, LOST_GRACE)) {
            expired = true
            if (listening) {
                listening = false
                call.discard()
            } else {
                call.close()
            }
            callOpen = false
        }
        pairingUntil?.takeIf { !now.isBefore(it) }?.let {
            pairingUntil = null
            send(FromPhone.PairingCode(null))
            if (linked) {
                codeShown = false
                send(FromPhone.Link(true))
                sendData()
            }
        }
        rest()
    }

    /** What is done in a pause: renewing the call, closing it, then leaving the conversation. */
    private suspend fun rest() {
        val ends = accessEnds()
        val busy = listening || voice != null || turns.any { !it.done && !it.approval && !it.dropped }
        if (busy) return
        if (opened && !renewed && ends != null &&
            ends.toEpochMilli() - clock.millis() < RENEWAL_MARGIN.inWholeMilliseconds
        ) {
            // The next take opens a new call. The badge is not told.
            renewed = true
            call.close()
        }
        if (callOpen && longSince(activeAt, idleAfter)) {
            call.close()
            closeCall()
        }
        leaveIfOld()
    }

    /** Runs on the coroutine of the conversation: it must not wait. */
    private fun onCall(event: CallEvent) {
        when (event) {
            is CallEvent.Opened -> post {
                opened = true
                renewed = false
            }
            is CallEvent.Audio -> if (sound.record(event.responseId, event.pcm)) post { syncPhone() }
            is CallEvent.Closed -> post { closed(event.cause) }
            else -> Unit
        }
    }

    private fun closed(cause: Throwable?) {
        val wasOpen = opened
        opened = false
        // Closed on purpose: whoever closed it has told the badge what it had to.
        if (cause == null) return
        closeFailure = when {
            cause is SessionExpired -> Failure.SessionExpired
            cause is ServerUnreachable -> Failure.NoNetwork
            // A connection that never opened, without an answer from the server.
            !wasOpen && cause is BridgeFailed && cause.code == null && cause.refusal == null -> Failure.NoNetwork
            else -> Failure.VoiceUnavailable
        }
        closeCall()
    }

    private fun broken(error: Exception) {
        val turn = turn(lastStart)
        if (!listening && (turn == null || turn.done)) return
        listening = false
        turn?.done = true
        val failure = when (error) {
            is SessionExpired -> Failure.SessionExpired
            is ServerUnreachable -> Failure.NoNetwork
            else -> Failure.VoiceUnavailable
        }
        send(FromPhone.Failed(lastStart, failure))
    }

    private fun titled(raw: String?) =
        shorten(raw.orEmpty().takeUnless { it.isBlank() || it == "New Chat" } ?: NEW_CONVERSATION, TITLE_LIMIT).first

    /** Reads the lists again. A failed read leaves the old ones. */
    private fun refresh() {
        val read = ++reads
        val id = currentId
        own.launch {
            val chats = attempt {
                web.recent(LISTED).sortedByDescending { it.updatedAt }.take(LISTED).map {
                    Listed(it.id, titled(it.title), whenLabel(Instant.ofEpochSecond(it.updatedAt), clock.instant(), zone))
                }
            }
            val chat = id?.let { attempt { web.chat(it) } }
            post {
                if (read != reads) return@post
                if (chats != null) {
                    list = chats
                    send(FromPhone.Conversations(list))
                }
                if (chat != null && id == currentId) show(chat)
            }
        }
    }

    private fun show(chat: JsonObject) {
        chat.string("title")?.let {
            if (titled(it) != title) {
                title = titled(it)
                send(FromPhone.Current(currentId, title))
            }
        }
        shown = branch(chat).mapNotNull { message ->
            val role = message.string("role")
            if (role != "user" && role != "assistant") return@mapNotNull null
            val text = shorten(plain(visibleText(message)), TEXT_LIMIT).first
            text.takeIf { it.isNotEmpty() }?.let { Message(role == "user", it) }
        }.takeLast(SHOWN_MESSAGES)
        send(FromPhone.Messages(shown))
    }

    private suspend fun <T> attempt(read: suspend () -> T): T? = try {
        read()
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (_: Exception) {
        null
    }
}
