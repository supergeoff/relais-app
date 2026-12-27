package relay

import java.io.ByteArrayOutputStream
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import relay.account.string
import relay.call.Call
import relay.call.CallEvent
import relay.call.Conversation
import relay.call.Speaker
import relay.call.Take
import relay.call.TurnEvent
import relay.call.callFailure
import relay.link.Failure
import relay.link.FromPhone
import relay.link.Message
import relay.link.Outcome
import relay.link.ToPhone
import relay.webui.NEW_TITLE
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
/** How long a question that the badge left may still go on in its conversation. */
private val SWITCH_WAIT = 30.seconds
/** A turn that hears nothing for this long, outside an approval and a delegated work, has failed. */
private val NO_NEWS = 180.seconds
private val CONVERSATION_WAIT = 5.seconds
/** How long after its answer an exchange still counts: the end of the answer is only looked at later. */
private val JUST_ANSWERED = 15.seconds
/** The cause of a lost call reaches the phone just after the take that it ended. */
private val CAUSE_DELAY = 200.milliseconds
/** 5 minutes of PCM 16 bit mono at 24 kHz. */
private const val MEMORY = 5 * 60 * 48_000

/** What happened to a take of the badge, for the sound that the host may make of it. */
enum class Cue {
    OPEN, SENT, CANCELLED,
    /** An alert was given to the badge, and the phone may be heard. */
    ALERT,
}

/** One link of the badge, given by [Phone.connected]: what comes through an older one is ignored. */
class Link internal constructor(internal val trial: Boolean = false) {
    /** The last `send` given to the phone, maybe not handled yet. */
    @Volatile
    internal var sent: UInt? = null
}

/**
 * The speaker that the conversation sees. In discreet mode the voice counts as heard without being
 * played. It keeps the sound of the voice that answers the last take, for `replay`: neither what the
 * voice says before delegating, nor an announcement.
 */
private class Sound(private val real: Speaker) : Speaker {
    @Volatile
    var discreet = false
        private set
    /** The speaker may have been used by an earlier phone. */
    private var handed = real.playedSamples()
    private var skipped = 0L

    /** The response whose sound is arriving, and the last one that started in discreet mode. */
    private var current: String? = null
    private var silent: String? = null

    /** The input item and the delegation of the take, then the response that answers it. */
    private var item: String? = null
    private var callId: String? = null
    private var target: String? = null
    private var memory = ByteArrayOutputStream()
    override val idle = MutableSharedFlow<Unit>(extraBufferCapacity = 64)
    override val available get() = real.available

    @Synchronized
    override fun play(pcm24k: ByteArray) {
        handed += pcm24k.size / 2
        if (discreet) silent = current
        // What started silently stays so, even with earphones plugged meanwhile.
        if (discreet || (current != null && current == silent)) {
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

    /** What waits to be heard counts as heard at once. True when this silenced the speaker. */
    @Synchronized
    fun setDiscreet(on: Boolean): Boolean {
        val silenced = on && !discreet
        if (silenced) {
            silent = current
            real.stop()
            skipped = maxOf(skipped, handed - real.playedSamples())
            idle.tryEmit(Unit)
        }
        discreet = on
        return silenced
    }

    @Synchronized
    fun expect(itemId: String) {
        item = itemId
    }

    @Synchronized
    fun started(id: String, itemId: String?, call: String?) {
        val answers = if (call == null) itemId != null && itemId == item else call == callId
        if (answers) {
            target = id
            memory = ByteArrayOutputStream()
        }
    }

    /** What [id] said before delegating is no answer. */
    @Synchronized
    fun delegated(id: String, call: String, itemId: String?) {
        if (itemId == null || itemId != item) return
        callId = call
        if (target == id) {
            target = null
            memory = ByteArrayOutputStream()
        }
    }

    /** True when it is the first sound in memory. */
    @Synchronized
    fun record(id: String, pcm: ByteArray): Boolean {
        current = id
        if (id != target) return false
        val empty = memory.size() == 0
        memory.write(pcm, 0, minOf(pcm.size, MEMORY - memory.size()))
        return empty
    }

    @Synchronized
    fun forget() {
        item = null
        callId = null
        target = null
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
 * rules of the fictitious phone. One coroutine owns the state: every method goes through its queue, except
 * [output], which first switches the sound from the calling thread.
 * [open] makes the call and its conversation, with the speaker and the listener that the phone gives.
 * [alerts] makes what tells the badge about Open WebUI, with the ways of the phone to reach it.
 * [ticks] is a monotonic time in milliseconds, for the delays; [clock] gives the dates. [accessEnds] is
 * when the access of the open call expires. [onCue] is told once each new `start` of the badge (unless its
 * take was already sent), the `send` of the take under way, its `discard` and each alert, never those of a
 * trial link.
 * It runs on the queue of the phone and must return at once.
 */
class Phone(
    scope: CoroutineScope,
    open: (Speaker, (CallEvent) -> Unit) -> Talk,
    private val web: WebUi,
    private val speaker: Speaker,
    private val clock: Clock,
    private val zone: ZoneId,
    private val name: String,
    private val ticks: () -> Long,
    private val idleAfter: () -> Duration = { 20.seconds },
    private val accessEnds: () -> Instant? = { null },
    private val onCue: (Cue) -> Unit = {},
    alerts: (tell: (FromPhone) -> Unit, talking: (chatId: String) -> Boolean, onAlert: () -> Unit) -> Alerts,
) {
    /** The question that a dictated take answers. */
    private class Dictation(val id: String, val question: Int)

    private class Turn(val number: UInt, val choice: Int, var newsAt: Long, val dictation: Dictation? = null) {
        /** The chat of the exchange, once there is one. */
        var chat: String? = null
        /** Its report is being collected: the voice may not have said everything. */
        var followed = false
        /** Its answer was given to the badge. */
        var answered = false
        var muted = false
        /** Discarded, or of a badge that restarted: nothing of it is said any more. */
        var dropped = false
        var done = false
        var approval = false
        /** The chat model has the request. */
        var delegated = false
        /** The voice of a take that waits for the conversation it goes to. */
        var held: ByteArrayOutputStream? = null
        var sent = false
        /** Why the call of this take was lost. */
        var lost: Failure? = null
    }

    /** A conversation that the badge chose and that [Talk.conversation] is not in yet. */
    private class Switch(val choice: Int, val id: String?, val deadline: Long)

    private val own = CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext.job))
    private val inbox = Channel<Pair<UInt?, suspend () -> Unit>>(Channel.UNLIMITED)
    private val out = Channel<FromPhone>(Channel.UNLIMITED)
    val messages: Flow<FromPhone> = out.receiveAsFlow()

    private val sound = Sound(speaker)

    /** The [CallEvent.Closed] seen, counted on the coroutine of the conversation. */
    private var closings = 0
    private val talk = open(sound, ::onCall)
    private val call = talk.call
    private val conversation = talk.conversation

    private var link: Link? = null
    private var session: String? = null
    private var linked = false
    /** When the link was lost, while it is. */
    private var lostAt: Long? = null
    private var expired = false

    private val turns = mutableListOf<Turn>()
    /** The take whose microphone is open. */
    private var mic: Turn? = null
    private var lastStart = 0u
    private var lastSent = 0u
    /** The last `send` that had no `start`. */
    private var refused = 0u
    /** Counts the choices of a conversation, and the one [Talk.conversation] is in. */
    private var choice = 0
    private var applied = 0
    private val switches = ArrayDeque<Switch>()

    private var currentId: String? = null
    private var title = NEW_CONVERSATION
    private var list = emptyList<Listed>()
    private var listDay: LocalDate? = null
    private var shown = emptyList<Message>()
    private var reads = 0
    private var usedAt: Long? = null

    private var callOpen = false
    /** The server said it was ready. */
    private var opened = false
    private var renewed = false
    /** [Call.closings] when the last take started. */
    private var startedAfter = 0
    private var closeFailure: Failure? = null
    private var activeAt = 0L

    /** The turn whose voice is being said, and what the badge was last told. */
    private var voice: UInt? = null
    private var told: UInt? = null
    /** [Speaker.playedSamples] at the end of the replay under way. */
    private var replayEnd: Long? = null
    private var answered: UInt? = null
    private var toldReplay = false

    private var pairingUntil: Long? = null
    private var code: UInt? = null

    /** Read by [talking] from the coroutine of the alerts. */
    @Volatile
    private var exchanges = emptySet<String>()
    /** Until when each chat just answered still counts, in [ticks]. */
    @Volatile
    private var justAnswered = emptyMap<String, Long>()
    /** The call that heard a dictated take, as [Call.closings] then: it must not be kept. */
    private var dictated: Int? = null

    /** How many wait, as last told to the badge. */
    private var waiting = 0
    /** An alert to be heard once the exchange is over. */
    private var alertHeld = false

    val alerts = alerts(::tell, ::talking) { post { if (linked) alertHeld = true; soundAlert() } }

    init {
        own.launch {
            for ((turn, action) in inbox) {
                try {
                    action()
                    advance()
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (error: Exception) {
                    turn?.let { broken(it, error) }
                }
                exchanges = if (!linked) emptySet() else (turns + listOfNotNull(mic))
                    .filter { here(it) && !it.dropped && it.dictation == null && (!it.done || (it.answered && it.followed)) }
                    .mapNotNullTo(mutableSetOf()) { it.chat }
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

    /** [turn] is the one that fails if the [action] does. */
    private fun post(turn: UInt? = null, action: suspend () -> Unit) {
        inbox.trySend(turn to action)
    }

    /** Sends to the badge in turn; nothing leaves without a link. */
    fun tell(message: FromPhone) = post {
        if (message is FromPhone.Waiting) waiting = message.count
        send(message)
    }

    /** Never over the microphone or an answer; dropped once nothing waits or the badge is gone. */
    private fun soundAlert() {
        if (!alertHeld) return
        val busy = mic != null || voice != null || turns.any { here(it) && !it.done && !it.approval && !it.dropped }
        if (linked && waiting > 0 && busy) return
        alertHeld = false
        if (linked && waiting > 0) cue(Cue.ALERT)
    }

    /** The badge is in an exchange with this chat, or just was answered there. From any thread. */
    internal fun talking(chatId: String) =
        chatId in exchanges || justAnswered[chatId]?.let { ticks() < it } == true

    private fun answeredIn(chatId: String) {
        val now = ticks()
        justAnswered = justAnswered.filterValues { it > now } + (chatId to now + JUST_ANSWERED.inWholeMilliseconds)
    }

    /**
     * The badge is there. The same [sessionId] within 10 s goes on, any other one is a restarted badge.
     * What comes next is given with the returned link.
     */
    fun connected(sessionId: String, trial: Boolean = false): Link {
        val opening = Link(trial)
        post {
            link = opening
            val resumed = sessionId == session && (linked || !longSince(lostAt, LOST_GRACE))
            if (!resumed && session != null) restart()
            session = sessionId
            linked = true
            lostAt = null
            expired = false
            if (usedAt == null) usedAt = ticks()
            leaveIfOld()
            send(FromPhone.Link(true))
            sendData()
            send(FromPhone.Messages(shown))
            // The real state of the voice, whatever the badge believes.
            told?.takeIf { it != voice }?.let { send(FromPhone.Speaking(it, false)) }
            told = null
            syncVoice()
            send(FromPhone.PairingCode(code))
            refresh()
            alerts.linked(!opening.trial)
        }
        return opening
    }

    /** The link is gone. The call lives 10 s more. */
    fun lost(link: Link) = post {
        if (link === this.link && linked) {
            linked = false
            lostAt = ticks()
            alertHeld = false
            alerts.linked(false)
        }
    }

    fun receive(link: Link, message: ToPhone) {
        if (message is ToPhone.Send) link.sent = message.turn
        val turn = when (message) {
            is ToPhone.Start -> message.turn
            is ToPhone.Send -> message.turn
            is ToPhone.Discard -> message.turn
            is ToPhone.Mute -> message.turn
            is ToPhone.Dictate -> message.turn
            else -> null
        }
        post(turn) {
            if (link !== this.link) return@post
            when (message) {
                is ToPhone.Start -> start(message.turn)
                is ToPhone.Send -> endTake(message.turn)
                is ToPhone.Discard -> discard(message.turn)
                is ToPhone.Mute -> mute(message.turn)
                // Its failure is that of the turn said again.
                ToPhone.Replay -> answered?.let { number -> post(number) { replay(number) } }
                is ToPhone.Select -> {
                    alerts.receive(message)
                    select(message.id)
                }
                ToPhone.NewConversation -> select(null)
                ToPhone.AskMessages -> send(FromPhone.Messages(shown))
                ToPhone.ForgetPhone -> forget()
                // Not [output]: its report must not fall behind the messages that follow.
                is ToPhone.Output -> report(sound.setDiscreet(!message.ear && !message.speaker))
                // The local server answers it.
                is ToPhone.Hello -> Unit
                // The Bluetooth layer keeps it.
                is ToPhone.Battery -> Unit
                is ToPhone.AlertReceived, is ToPhone.OpenAlert, is ToPhone.Choose, is ToPhone.Decide ->
                    alerts.receive(message)
                is ToPhone.Dictate -> start(message.turn, Dictation(message.id, message.question))
                is ToPhone.Awake -> if (message.on) {
                    // The timer may have been stopped meanwhile.
                    rest()
                    refresh()
                }
            }
        }
    }

    /** The voice of the microphone, PCM 16 bit mono at 16 kHz. */
    fun audio(link: Link, turn: Int, pcm16k: ByteArray) {
        val copy = pcm16k.copyOf()
        post(turn.toUInt()) {
            val open = mic
            if (link !== this.link || open == null || turn.toUInt() != open.number) return@post
            val held = open.held
            if (held == null) call.audio(copy) else if (held.size() < MEMORY) held.write(copy)
        }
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

    private fun canReplay() = sound.discreet && sound.available && answered != null && sound.remembers()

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

    private fun longSince(since: Long?, time: Duration) = since != null && ticks() - since >= time.inWholeMilliseconds

    private fun turn(number: UInt) =
        mic?.takeIf { it.number == number } ?: turns.lastOrNull { it.number == number && !it.dropped }

    private fun here(turn: Turn) = turn.choice == choice

    /** A wait on the conversation, which must not hold the phone for ever. Null when it did not come. */
    private suspend fun <T> bounded(wait: suspend () -> T): T? {
        val result: Deferred<T> = own.async { wait() }
        return withTimeoutOrNull(CONVERSATION_WAIT) { result.await() }
    }

    private fun stopReplay() {
        if (replayEnd == null) return
        replayEnd = null
        voice = null
        sound.stop()
        syncVoice()
    }

    private suspend fun start(number: UInt, dictation: Dictation? = null) {
        if (number == lastStart) return
        stopReplay()
        // The timer may have been stopped meanwhile.
        rest()
        lastStart = number
        // A take that is already over has no microphone to announce.
        if (link?.sent != number) cue(Cue.OPEN)
        callOpen = true
        closeFailure = null
        activeAt = ticks()
        voice = null
        syncVoice()
        answered = null
        sound.forget()
        syncPhone()
        turns.forEach { it.muted = true }
        val turn = Turn(number, choice, ticks(), dictation)
        turn.chat = currentId
        mic = turn
        // While a question ends in the conversation left, this one waits for the new one.
        if (turn.choice == applied) begin() else turn.held = ByteArrayOutputStream()
    }

    private fun cue(cue: Cue) {
        if (link?.trial == false) onCue(cue)
    }

    private suspend fun begin() {
        conversation.interrupt()
        startedAfter = call.startTake().await()
    }

    private fun endTake(number: UInt) {
        val turn = mic?.takeIf { it.number == number }
        if (turn == null) {
            // A repeated `send` does nothing more; one that was never started gets its end.
            if (number != lastSent && number != refused) {
                refused = number
                send(FromPhone.Failed(number, Failure.NotUnderstood))
            }
            return
        }
        mic = null
        cue(Cue.SENT)
        lastSent = number
        activeAt = ticks()
        turn.newsAt = activeAt
        turn.sent = true
        turn.lost = closeFailure
        turns.removeAll { it.done || it.dropped }
        turns += turn
        if (turn.held == null) transcribe(turn)
    }

    private fun transcribe(turn: Turn) {
        if (turn.dictation != null) dictated = call.closings
        // Started at once: the call must end this take before a following `start` opens another one.
        own.launch(start = CoroutineStart.UNDISPATCHED) {
            val take = try {
                call.endTake().also { if (it == Take.Unavailable) delay(CAUSE_DELAY) }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (error: Exception) {
                post(turn.number) { throw error }
                return@launch
            }
            post(turn.number) { taken(turn, take) }
        }
    }

    private suspend fun taken(turn: Turn, take: Take) {
        if (turn.dropped || turn.done) return
        turn.newsAt = ticks()
        turn.dictation?.let { return dictation(turn, it, take) }
        when (take) {
            is Take.Understood -> understood(turn, take)
            Take.NotUnderstood -> finish(turn, FromPhone.Failed(turn.number, Failure.NotUnderstood))
            Take.Unavailable ->
                finish(turn, FromPhone.Failed(turn.number, turn.lost ?: Failure.VoiceUnavailable))
        }
    }

    /** The sentence goes to the request alone: neither to the conversation nor to the badge. */
    private suspend fun dictation(turn: Turn, dictation: Dictation, take: Take) {
        turn.done = true
        turns.remove(turn)
        activeAt = ticks()
        if (take == Take.Unavailable) {
            result(dictation, outcome(turn.lost ?: Failure.VoiceUnavailable))
        } else {
            val text = (take as? Take.Understood)?.text
            val badge = session
            own.launch {
                // Null when another question follows: its alert says so.
                val outcome = alerts.dictated(dictation.id, dictation.question, text) ?: return@launch
                post { if (session == badge) result(dictation, outcome) }
            }
        }
        forgetDictation()
    }

    private fun result(dictation: Dictation, outcome: Outcome) = send(FromPhone.AlertResult(dictation.id, outcome))

    private fun outcome(failure: Failure) = when (failure) {
        Failure.NoNetwork -> Outcome.NoNetwork
        Failure.SessionExpired -> Outcome.SessionExpired
        else -> Outcome.Failed
    }

    /** Closes the call that heard a dictated sentence, once nothing else needs it. */
    private suspend fun forgetDictation() {
        val heard = dictated ?: return
        val needed = mic != null || voice != null || switches.isNotEmpty() ||
            turns.any { here(it) && !it.dropped && !it.approval && (!it.done || it.followed) }
        if (needed) return
        dictated = null
        // Else that call is already gone.
        if (call.closings != heard) return
        call.close()
        closeCall()
    }

    private suspend fun understood(turn: Turn, take: Take.Understood) {
        if (here(turn)) {
            usedAt = ticks()
            send(FromPhone.Understood(turn.number, shorten(take.text, TEXT_LIMIT).first))
            if (turn.number == lastStart) sound.expect(take.lastItemId)
        }
        val events = bounded { conversation.take(take) }
            ?: return finish(turn, FromPhone.Failed(turn.number, Failure.VoiceUnavailable))
        // Muted before it was understood, or already followed by another take.
        if (turn.muted || turn.number != lastStart || !here(turn)) conversation.mute()
        turn.followed = true
        own.launch {
            events.collect { event -> post(turn.number) { happened(turn, event) } }
            post(turn.number) { reported(turn) }
        }
    }

    /** Nothing more comes for this turn. */
    private fun reported(turn: Turn) {
        // Without an outcome, the badge must not wait for the last turn sent.
        if (!turn.done && !turn.dropped && !turn.approval && turn.number == lastSent) {
            finish(turn, FromPhone.Failed(turn.number, Failure.ModelFailed))
        }
        turn.done = true
        turn.followed = false
        if (turn.answered && linked) turn.chat?.let(::answeredIn)
        turns.remove(turn)
        refresh()
    }

    private fun happened(turn: Turn, event: TurnEvent) {
        if (turn.dropped) return
        turn.newsAt = ticks()
        when (event) {
            is TurnEvent.Current -> {
                turn.chat = event.id
                if (here(turn)) {
                    currentId = event.id
                    title = titled(event.title)
                    send(FromPhone.Current(currentId, title))
                    refresh()
                }
            }
            is TurnEvent.Spoken -> {
                if (event.on) {
                    if (here(turn) && !turn.muted && !sound.discreet) {
                        stopReplay()
                        voice = turn.number
                    }
                } else if (voice == turn.number && replayEnd == null) {
                    voice = null
                    activeAt = ticks()
                }
                syncVoice()
            }
            TurnEvent.Working, TurnEvent.Approval -> {
                turn.delegated = true
                turn.approval = event == TurnEvent.Approval
                // The approval is announced, and the work resumed, before the call may close.
                activeAt = ticks()
                if (turn.approval && here(turn)) send(FromPhone.Approval(turn.number))
            }
            is TurnEvent.Answer -> {
                if (here(turn)) {
                    usedAt = ticks()
                    if (turn.number == lastStart) answered = turn.number
                    val (text, cut) = shorten(plain(event.text), TEXT_LIMIT)
                    finish(turn, FromPhone.Answer(turn.number, text, cut))
                    if (linked) {
                        turn.answered = true
                        turn.chat?.let(::answeredIn)
                    }
                    syncPhone()
                } else {
                    turn.done = true
                }
                refresh()
            }
            is TurnEvent.Failed -> {
                finish(turn, FromPhone.Failed(turn.number, event.failure))
                refresh()
            }
            // The end of the report says the rest.
            TurnEvent.Replaced -> Unit
        }
    }

    /** `answer` or `failed`, unless the badge left the conversation: it reads the messages there. */
    private fun finish(turn: Turn, last: FromPhone) {
        turn.done = true
        activeAt = ticks()
        if (here(turn)) send(last)
    }

    private suspend fun discard(number: UInt) {
        val turn = turn(number) ?: return
        if (!turn.done) cue(Cue.CANCELLED)
        turn.dropped = true
        if (turn === mic) mic = null
        if (number != lastStart || turn.held != null) return
        // False while an earlier take awaits its result: the call goes on with it.
        if (call.discard()) closeCall()
    }

    private fun closeCall() {
        if (!callOpen) return
        callOpen = false
        send(FromPhone.CallClosed(lastStart))
    }

    private fun mute(number: UInt) {
        activeAt = ticks()
        if (voice == number) stopReplay()
        turn(number)?.muted = true
        if (voice == number || number == lastStart) conversation.mute()
        if (voice == number) voice = null
        syncVoice()
    }

    private fun replay(number: UInt) {
        if (!canReplay() || voice != null || mic != null) return
        activeAt = ticks()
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
        activeAt = ticks()
        syncVoice()
    }

    /**
     * From any thread: when this switches to discreet, the voice is stopped on return, and the badge is
     * told in turn. A replay already under way in discreet mode goes on.
     */
    fun output(discreet: Boolean) {
        val silenced = sound.setDiscreet(discreet)
        post { report(silenced) }
    }

    private fun report(silenced: Boolean) {
        if (silenced) {
            // A replay queued before the switch may have started since.
            stopReplay()
            replayEnd = null
            voice = null
            activeAt = ticks()
            syncVoice()
        }
        toldReplay = canReplay()
        send(FromPhone.Phone(name, toldReplay))
    }

    /** The badge leaves the conversation: a question already sent goes on there, without sound. */
    private suspend fun leave() {
        stopReplay()
        conversation.mute()
        voice = null
        syncVoice()
        val asking = turns.any { !it.done && !it.dropped && !it.delegated }
        // A dictated take is not of the conversation left.
        val open = mic?.takeIf { it.dictation == null }
        if (open != null) mic = null
        if (open != null && open.held == null) {
            // Closing the call would lose the answer still awaited: the open take is ended and ignored.
            if (asking) own.launch(start = CoroutineStart.UNDISPATCHED) { call.endTake() } else call.discard()
        }
        choice++
        turns.forEach { it.muted = true }
        answered = null
        sound.forget()
        shown = emptyList()
        syncPhone()
    }

    private suspend fun select(id: String?) {
        leave()
        currentId = id
        title = list.firstOrNull { it.id == id }?.title ?: NEW_CONVERSATION
        if (id != null) usedAt = ticks()
        send(FromPhone.Current(currentId, title))
        send(FromPhone.Messages(shown))
        switches += Switch(choice, id, ticks() + SWITCH_WAIT.inWholeMilliseconds)
        refresh()
    }

    /**
     * Moves [Talk.conversation] to the conversations chosen, each one once the questions sent before are
     * answered or delegated, then lets the takes that waited for it go.
     */
    private suspend fun advance() {
        while (true) {
            val next = switches.firstOrNull() ?: return
            // A sentence still being dictated needs the call too, though its take is not among the turns yet.
            val dictating = mic?.takeIf { it.dictation != null && it.held == null }
            val waited = (turns + listOfNotNull(dictating))
                .filter { it.choice < next.choice && !it.done && !it.dropped && !it.delegated }
            if (waited.isNotEmpty() && ticks() < next.deadline) return
            waited.forEach {
                it.dropped = true
                it.dictation?.let { dictation -> result(dictation, Outcome.Failed) }
            }
            switches.removeFirst()
            applied = next.choice
            bounded { conversation.select(next.id) }
            val held = (turns.filter { !it.dropped } + listOfNotNull(mic))
                .filter { it.choice == applied && it.held != null }
            for (turn in held) {
                val voice = turn.held?.toByteArray() ?: continue
                turn.held = null
                turn.newsAt = ticks()
                begin()
                call.audio(voice)
                if (turn.sent) transcribe(turn)
            }
            // The call of the conversation left is closed, unless a take opens the next one.
            if (held.isEmpty() && mic == null && turns.none { it.held != null && !it.dropped }) closeCall()
        }
    }

    /** Leaves a conversation unused for too long. The badge can only be told while linked. */
    private suspend fun leaveIfOld() {
        if (!linked || callOpen || currentId == null || !longSince(usedAt, CONVERSATION_KEPT)) return
        if (switches.isNotEmpty() || turns.any { here(it) && !it.done && !it.approval && !it.dropped }) return
        select(null)
    }

    /** Nothing of the turns under way is said any more, and the conversation chosen is taken at once. */
    private suspend fun abandon() {
        leave()
        mic = null
        turns.forEach { it.dropped = true }
        conversation.interrupt()
        call.close()
        callOpen = false
        switches.lastOrNull()?.let {
            switches.clear()
            applied = it.choice
            bounded { conversation.select(it.id) }
        }
        applied = choice
    }

    private suspend fun forget() {
        abandon()
        // Any six digits do: nothing is really paired.
        code = (100_000 + Math.floorMod(clock.millis() * 7_919, 900_000L)).toUInt()
        send(FromPhone.PairingCode(code))
        pairingUntil = ticks() + PAIRING.inWholeMilliseconds
    }

    /** The badge restarted: turn numbers start again at 1, and nothing of before must reach it. */
    private suspend fun restart() {
        abandon()
        lastStart = 0u
        lastSent = 0u
        refused = 0u
        told = null
    }

    private suspend fun tick() {
        // An audio output may come or go at any time.
        syncPhone()
        if (!linked && !expired && longSince(lostAt, LOST_GRACE)) {
            expired = true
            val open = mic
            mic = null
            if (open == null) call.close() else if (open.held == null) call.discard()
            callOpen = false
        }
        pairingUntil?.takeIf { ticks() >= it }?.let {
            pairingUntil = null
            code = null
            send(FromPhone.PairingCode(null))
            if (linked) {
                send(FromPhone.Link(true))
                sendData()
                refresh()
            }
        }
        turns.filter { !it.done && !it.dropped && !it.delegated && longSince(it.newsAt, NO_NEWS) }.forEach {
            val dictation = it.dictation
            if (dictation == null) {
                finish(it, FromPhone.Failed(it.number, Failure.VoiceUnavailable))
            } else {
                result(dictation, Outcome.Failed)
            }
            it.dropped = true
        }
        if (linked && listDay != null && listDay != today()) refresh()
        rest()
        soundAlert()
    }

    private fun today() = clock.instant().atZone(zone).toLocalDate()

    /** What is done in a pause: renewing the call, closing it, then leaving the conversation. */
    private suspend fun rest() {
        forgetDictation()
        val busy = mic != null || voice != null || switches.isNotEmpty() ||
            turns.any { !it.done && !it.approval && !it.dropped }
        if (busy) return
        // A turn already answered stays in the list while the voice has not said it: the call must last.
        if (opened && !renewed && turns.none { !it.approval && !it.dropped } && endsSoon()) {
            // The next take opens a new call. The badge is not told.
            renewed = true
            call.close()
        }
        if (callOpen && longSince(activeAt, idleAfter())) {
            call.close()
            closeCall()
        }
        leaveIfOld()
    }

    private fun endsSoon(): Boolean {
        val ends = try {
            accessEnds()
        } catch (_: Exception) {
            null
        } ?: return false
        return ends.toEpochMilli() - clock.millis() < RENEWAL_MARGIN.inWholeMilliseconds
    }

    /** Runs on the coroutine of the conversation: it must not wait. */
    private fun onCall(event: CallEvent) {
        when (event) {
            is CallEvent.Opened -> post {
                opened = true
                renewed = false
            }
            is CallEvent.ResponseStarted -> sound.started(event.responseId, event.itemId, event.callId)
            is CallEvent.FunctionRequested -> {
                sound.delegated(event.responseId, event.callId, event.itemId)
                post { syncPhone() }
            }
            is CallEvent.Audio -> if (sound.record(event.responseId, event.pcm)) post { syncPhone() }
            is CallEvent.Closed -> {
                val number = ++closings
                post { closed(number, event.cause) }
            }
            else -> Unit
        }
    }

    private fun closed(number: Int, cause: Throwable?) {
        opened = false
        // Of a call before the last take, or closed on purpose by who told the badge what it had to.
        if (number <= startedAfter || cause == null) return
        val failure = callFailure(cause)
        closeFailure = failure
        turns.filter { !it.done }.forEach { it.lost = failure }
        closeCall()
    }

    /** An action of turn [number] failed: that turn ends, and its call with it. */
    private suspend fun broken(number: UInt, error: Exception) {
        // A turn already answered has left the list: replaying it can still fail.
        val broken = turn(number)?.also {
            it.dropped = true
            if (it === mic) mic = null
        }
        val dictation = broken?.dictation
        if (dictation == null) {
            send(FromPhone.Failed(number, callFailure(error)))
        } else {
            result(dictation, outcome(callFailure(error)))
        }
        voice = null
        replayEnd = null
        syncVoice()
        try {
            call.close()
            closeCall()
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: Exception) {
            // The badge already has the failure.
        }
    }

    private fun titled(raw: String?) =
        shorten(raw.orEmpty().takeUnless { it.isBlank() || it == NEW_TITLE } ?: NEW_CONVERSATION, TITLE_LIMIT).first

    /** Reads the lists again. A failed read leaves the old ones. */
    private fun refresh() {
        val read = ++reads
        val id = currentId
        listDay = today()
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
