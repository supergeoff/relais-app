package relay

import java.text.Normalizer
import java.time.Clock
import java.util.Locale
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import relay.account.ServerError
import relay.account.ServerUnreachable
import relay.account.SessionExpired
import relay.account.long
import relay.account.string
import relay.link.AlertAsk
import relay.link.AlertChoice
import relay.link.AlertKind
import relay.link.FromPhone
import relay.link.Outcome
import relay.link.ToPhone
import relay.link.WaitingItem
import relay.webui.Answer
import relay.webui.AnswerState
import relay.webui.Ask
import relay.webui.Change
import relay.webui.ChatSummary
import relay.webui.LiveEvent
import relay.webui.NEW_TITLE
import relay.webui.Question
import relay.webui.Reply
import relay.webui.WaitingRequest
import relay.webui.WebUi
import relay.webui.answerState
import relay.webui.branch
import relay.webui.chatMessages
import relay.webui.currentId
import relay.webui.field
import relay.webui.flag
import relay.webui.items
import relay.webui.pendingRequest
import relay.webui.visibleText

/** The novelties of this long are announced by one alert. */
private val GROUP = 1.seconds
private val UNREACHED = 30.seconds
private val RETRY = 5.seconds
/** How long a chat stays quiet before its answer is taken as finished. */
private val SETTLE = 10.seconds
/** In seconds: a longer answer is announced even when it was read. */
private const val LONG_ANSWER = 60
private const val ALERTED = 50
private const val BEGINNING = 300
private const val MODEL_FAILED = "Le modèle a échoué"
private const val CHOICES = 12
private const val LABEL_LIMIT = 80
private const val DETAIL_LIMIT = 160

private val ACCENTS = Regex("\\p{M}+")
private val SEPARATORS = Regex("[^\\p{L}\\p{N}]+")

/** Sets the ids of an [Alerts] apart from those the badge may still hold from another one. */
internal fun newRun() = "%08x-".format(Random.nextInt())

/** When finished answers were last looked at, in seconds. */
interface Seen {
    var at: Long?
}

/**
 * What waits for the user in Open WebUI, what the badge is told of it, and the answers sent back.
 * One coroutine owns the state: every method goes through its queue. The events only say which chat
 * to read again.
 */
class Alerts(
    scope: CoroutineScope,
    private val web: WebUi,
    private val clock: Clock,
    /** Sends to the badge; nothing leaves without a link. */
    private val tell: (FromPhone) -> Unit,
    /** The badge is in an exchange with this chat. */
    private val talking: (chatId: String) -> Boolean,
    /** False when the phone must not be disturbed. */
    private val audible: () -> Boolean = { true },
    /** True when the badge has not received a blocked chat within 30 s, then false once it is settled or received. */
    private val unreached: (chatId: String, on: Boolean) -> Unit = { _, _ -> },
    private val onAlert: () -> Unit = {},
    private val seen: Seen,
    private val run: String = newRun(),
) {
    /** What waits in a chat, as the badge knows it. */
    private sealed class Entry(val id: String, val number: Int, val chatId: String, var title: String, val updatedAt: Long) {
        var received = false
        /** Its rank among the alerts sent, 0 when it was only listed. */
        var alerted = 0
        /** What was listed to the badge with its alert. */
        var group = emptyList<Entry>()
    }

    /** A request that blocks the chat. */
    private class Blocked(id: String, number: Int, val request: WaitingRequest, title: String, updatedAt: Long) :
        Entry(id, number, request.chatId, title, updatedAt) {
        /** To the first questions, in order. */
        val answers = mutableListOf<Answer>()
        var reported = false
        var timer: Job? = null
    }

    /** A finished answer. */
    private class Finished(
        id: String,
        number: Int,
        chatId: String,
        val messageId: String,
        val text: String,
        /** When the chat had been read, as it was announced. */
        val lastReadAt: Long,
        title: String,
        updatedAt: Long,
    ) : Entry(id, number, chatId, title, updatedAt)

    private val own = CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext.job))
    private val inbox = Channel<() -> Unit>(Channel.UNLIMITED)

    /** By chat: a request, or else its last finished answer. */
    private val entries = LinkedHashMap<String, Entry>()
    /** Answered: what is read late must not alert again. */
    private val settled = mutableSetOf<Triple<String, String, String>>()
    private val resolving = mutableSetOf<String>()
    private val reading = mutableSetOf<String>()
    private val again = mutableSetOf<String>()
    /** Blocked chats whose next reading is tried once more if it fails. */
    private val retried = mutableSetOf<String>()
    private val fresh = mutableListOf<Entry>()
    private var grouping = false
    private var linked = false
    /** The quiet time after the last end of answer of each chat. */
    private val settling = mutableMapOf<String, Job>()
    /** Chats whose next reading looks for a finished answer. */
    private val due = mutableSetOf<String>()
    /** Messages already announced, oldest first. */
    private val announced = LinkedHashSet<String>()
    private var catching = false
    private var catchAgain = false
    /** Chats whose finished answer is being read. */
    private val answering = mutableSetOf<String>()
    /** Chats read elsewhere while they were being fetched. */
    private val readMeanwhile = mutableSetOf<String>()
    /** An answer was not looked at: only a complete catch-up moves [seen] again. */
    private var behind = false
    private var failures = 0
    private var numbers = 0
    private var alerts = 0
    private val running = MutableStateFlow(0)

    /** How many delays are running: a phone that suspends its processor meanwhile would stretch them. */
    val delays = running.asStateFlow()

    init {
        own.launch {
            for (action in inbox) {
                try {
                    action()
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (_: Exception) {
                    // The next signal reads again.
                }
            }
        }
    }

    private fun post(action: () -> Unit) {
        inbox.trySend(action)
    }

    private suspend fun pause(time: Duration) {
        running.update { it + 1 }
        try {
            delay(time)
        } finally {
            running.update { it - 1 }
        }
    }

    /** Until cancelled. */
    suspend fun follow(events: Flow<LiveEvent>) {
        events.collect { post { happened(it) } }
    }

    fun linked(on: Boolean) = post {
        linked = on
        if (!on) return@post
        tellWaiting()
        // Those still being grouped are about to be announced.
        val missed = entries.values.filter { !it.received && it !in fresh }
        missed.maxWithOrNull(compareBy<Entry>({ it is Blocked }, { it.alerted }, { it.updatedAt }, { it.number }))?.let {
            it.group = missed
            it.alerted = ++alerts
            val sound = audible()
            tell(alert(it, sound))
            if (sound) onAlert()
        }
        catchUp()
    }

    fun receive(message: ToPhone) = post {
        when (message) {
            is ToPhone.AlertReceived -> byId(message.id)?.let(::received)
            is ToPhone.OpenAlert -> open(message.id)
            is ToPhone.Choose -> choose(message)
            is ToPhone.Decide -> decide(message.id, message.allow)
            is ToPhone.Select -> (entries[message.id] as? Finished)?.let(::drop)
            else -> Unit
        }
    }

    /**
     * Answers this question with what was dictated; [text] is null when nothing was understood. Returns null
     * when another question follows: its `alert` is the reply.
     */
    suspend fun dictated(id: String, question: Int, text: String?): Outcome? {
        val outcome = CompletableDeferred<Outcome?>()
        val cancelled = own.coroutineContext.job.invokeOnCompletion { outcome.complete(Outcome.Failed) }
        post {
            try {
                dictate(id, question, text) { outcome.complete(it) }
            } catch (error: Exception) {
                outcome.complete(Outcome.Failed)
                throw error
            }
        }
        return try {
            outcome.await()
        } finally {
            cancelled.dispose()
        }
    }

    private fun happened(event: LiveEvent) {
        when (event) {
            LiveEvent.Joined -> {
                join(retry = true)
                catchUp()
            }
            LiveEvent.Lost -> Unit
            is LiveEvent.Changed -> when (event.change) {
                Change.BLOCKED -> {
                    retried += event.chatId
                    read(event.chatId)
                }
                Change.OUTPUT -> reread(event.chatId)
                Change.FINISHED, Change.FAILED -> {
                    reread(event.chatId)
                    settle(event.chatId)
                }
                Change.READ -> {
                    if (catching || event.chatId in answering) readMeanwhile += event.chatId
                    (entries[event.chatId] as? Finished)?.let(::drop)
                }
            }
        }
    }

    private fun reread(chatId: String) {
        if (entries[chatId] is Blocked || chatId in reading) read(chatId)
    }

    private fun settle(chatId: String) {
        settling.remove(chatId)?.cancel()
        settling[chatId] = own.launch {
            pause(SETTLE)
            post {
                settling -= chatId
                // What ends while the badge is away is caught up on its return.
                if (linked) {
                    due += chatId
                    read(chatId)
                }
            }
        }
    }

    /** The unread answers that ended since the last time they were looked at. */
    private fun catchUp(retry: Boolean = true) {
        if (!linked) return
        val since = seen.at ?: run {
            seen.at = clock.instant().epochSecond
            return
        }
        if (catching) {
            catchAgain = true
            return
        }
        catching = true
        readMeanwhile.retainAll(answering)
        val failedBefore = failures
        own.launch {
            var complete = true
            val recent = attempt { web.recent(LISTED) }
            val chats = recent.orEmpty().filter { it.updatedAt > since && it.lastReadAt < it.updatedAt }.mapNotNull {
                try {
                    it to web.chat(it.id)
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (error: Exception) {
                    if (error !is ServerError || !error.meansNoChat()) complete = false
                    null
                }
            }
            post {
                catching = false
                recent?.forEach(::dropIfRead)
                if (linked) {
                    chats.forEach { (summary, chat) ->
                        look(chat, summary, read = summary.id in readMeanwhile, missed = true)
                    }
                }
                if (recent == null || !complete) {
                    lost(retry)
                } else if (linked && failures == failedBefore) {
                    behind = false
                    recent.maxOfOrNull { it.updatedAt }?.let { advance(recent, it) }
                }
                if (catchAgain) {
                    catchAgain = false
                    catchUp()
                }
            }
        }
    }

    /** Read elsewhere since it was announced, maybe while the server could not say so. */
    private fun dropIfRead(chat: ChatSummary) {
        val known = entries[chat.id] as? Finished ?: return
        if (chat.lastReadAt > known.lastReadAt && chat.lastReadAt >= known.updatedAt) drop(known)
    }

    /** Something could not be read: it is caught up once, shortly after. */
    private fun lost(retry: Boolean) {
        behind = true
        failures++
        if (!retry) return
        own.launch {
            pause(RETRY)
            post { catchUp(retry = false) }
        }
    }

    /** Moves [seen] to [time], by the server's clock, but never past a chat whose answer is still to be read. */
    private fun advance(list: List<ChatSummary>, time: Long) {
        val pending = settling.keys + due + answering
        val held = list.filter { it.id in pending }.minOfOrNull { it.updatedAt - 1 }
        val to = minOf(time, held ?: time)
        seen.at = maxOf(seen.at ?: to, to)
    }

    /** The answer the chat ends on, once it is written. */
    private fun finished(chat: JsonObject): JsonObject? {
        val message = chatMessages(chat)[currentId(chat) ?: return null] as? JsonObject ?: return null
        return message.takeIf { it.string("role") == "assistant" && it["done"].flag() == true }
    }

    /** Announces the answer the chat ends on. A [missed] one that was read is left alone, however long. */
    private fun look(chat: JsonObject, summary: ChatSummary, read: Boolean, missed: Boolean) {
        val chatId = summary.id
        val message = finished(chat) ?: return
        val messageId = message.string("id") ?: return
        val known = entries[chatId] as? Finished
        if (known?.messageId == messageId) return
        known?.let(::drop)
        if (entries[chatId] is Blocked || pendingRequest(chatId, chat) != null) return
        // Heard on the badge: what the exchange writes to the chat must not make it new again.
        if (talking(chatId)) return remember(messageId)
        // With a delegation, what was spoken only announced the work: the answer came after.
        val voice = message["meta"].field("voice")
        val said = voice.field("function_call_id") == null && voice.field("speech").items().isNotEmpty()
        if (messageId in announced || said) return
        val updatedAt = summary.updatedAt
        if ((read || summary.lastReadAt >= updatedAt) && (missed || !long(chat, updatedAt))) return
        remember(messageId)
        val failed = answerState(message) == AnswerState.Failed
        val text = plain(visibleText(message)).ifEmpty { if (failed) MODEL_FAILED else "" }
        ++numbers
        add(Finished("$run$numbers", numbers, chatId, messageId, shorten(text, BEGINNING).first, summary.lastReadAt, titled(chat.string("title")), updatedAt))
    }

    private fun remember(messageId: String) {
        announced += messageId
        if (announced.size > ALERTED) announced.remove(announced.first())
    }

    /** Whether the answer took long enough for the user to have left. */
    private fun long(chat: JsonObject, updatedAt: Long): Boolean {
        val question = branch(chat).lastOrNull { it.string("role") == "user" } ?: return false
        val time = question.long("timestamp") ?: return false
        // Seconds, or milliseconds as the web page writes them.
        val asked = if (time > 100_000_000_000) time / 1_000 else time
        return updatedAt - asked > LONG_ANSWER
    }

    private fun drop(entry: Entry) {
        remove(entry)
        tell(FromPhone.AlertGone(entry.id))
        tellWaiting()
    }

    private fun join(retry: Boolean) {
        own.launch {
            val waiting = attempt { web.waiting() }
            // Those known may have been handled meanwhile.
            post {
                val blocked = entries.values.filterIsInstance<Blocked>().map { it.chatId }
                (waiting.orEmpty() + blocked).distinct().forEach(::read)
            }
            if (waiting == null && retry) {
                pause(RETRY)
                post { join(retry = false) }
            }
        }
    }

    /** One reading of a chat at a time, and one more after it for what was signalled meanwhile. */
    private fun read(chatId: String) {
        if (!reading.add(chatId)) {
            again += chatId
            return
        }
        val retry = retried.remove(chatId)
        val answered = due.remove(chatId)
        if (answered) {
            answering += chatId
            readMeanwhile -= chatId
        }
        own.launch {
            var gone = false
            val chat = attempt {
                try {
                    web.chat(chatId)
                } catch (error: ServerError) {
                    gone = error.meansNoChat()
                    throw error
                }
            }
            // Only the list says when a chat was read.
            val list = if (answered && chat != null) attempt { web.recent(LISTED) } else null
            post {
                reading -= chatId
                var readNow = false
                if (answered) {
                    answering -= chatId
                    readNow = chatId in readMeanwhile
                    if (!gone && (chat == null || list == null)) lost(retry = true)
                }
                if (again.remove(chatId)) read(chatId)
                if (chat != null) {
                    apply(chatId, chat)
                    val summary = list?.firstOrNull { it.id == chatId }
                    if (summary != null && linked) {
                        look(chat, summary, readNow, missed = false)
                        // Unless the answer is still being written.
                        if (!behind && !catching && finished(chat) != null) advance(list, summary.updatedAt)
                    }
                    return@post
                }
                (entries[chatId] as? Blocked)?.let { if (gone) forgetIfDeleted(it) }
                if (retry) {
                    own.launch {
                        pause(RETRY)
                        post { read(chatId) }
                    }
                }
            }
        }
    }

    /** What a chat that was deleted answers, and also some refusals. */
    private fun ServerError.meansNoChat() = status == 401 || status == 404

    /** Removes the request once the server's list confirms that nothing waits in its chat. */
    private fun forgetIfDeleted(entry: Blocked) {
        own.launch {
            val waiting = attempt { web.waiting() } ?: return@launch
            post {
                if (entry.chatId !in waiting && current(entry)) drop(entry)
            }
        }
    }

    private fun apply(chatId: String, chat: JsonObject) {
        val found = pendingRequest(chatId, chat)?.takeIf { it.key !in settled }
        // A finished answer stays until a request replaces it.
        val known = entries[chatId].let { if (found == null) it as? Blocked else it }
        val title = titled(chat.string("title"))
        if (known is Blocked && found != null && known.request.key == found.key && content(known.request) == content(found)) {
            known.title = title
            return
        }
        if (known != null) {
            remove(known)
            tell(FromPhone.AlertGone(known.id))
        }
        if (found != null) {
            ++numbers
            add(Blocked("$run$numbers", numbers, found, title, chat.long("updated_at") ?: 0))
        }
        if (known != null) tellWaiting()
    }

    /** All that the user was shown of a request, and can answer. */
    private fun content(request: WaitingRequest): Any = when (val ask = request.ask) {
        is Ask.Permission -> ask.tool to ask.arguments
        is Ask.Questions -> ask.list.map { question ->
            listOf(question.id, question.text, question.other, question.options.map { it.label to it.description })
        }
    }

    private fun add(entry: Entry) {
        entries[entry.chatId] = entry
        fresh += entry
        // Only a blocked chat is worth a notification on the phone.
        if (entry is Blocked) {
            entry.timer = own.launch {
                pause(UNREACHED)
                post {
                    if (current(entry) && !entry.received) {
                        entry.reported = true
                        unreached(entry.chatId, true)
                    }
                }
            }
        }
        if (grouping) return
        grouping = true
        own.launch {
            pause(GROUP)
            post(::announce)
        }
    }

    private fun current(entry: Entry) = entries[entry.chatId] === entry

    private fun byId(id: String) = entries.values.firstOrNull { it.id == id }

    private fun newestFirst() =
        compareByDescending<Entry> { it is Blocked }.thenByDescending { it.updatedAt }.thenByDescending { it.number }

    private fun announce() {
        grouping = false
        val group = fresh.filter(::current).sortedWith(newestFirst())
        fresh.clear()
        val first = group.firstOrNull() ?: return
        first.group = group
        first.alerted = ++alerts
        val sound = audible()
        tell(alert(first, sound))
        tellWaiting()
        if (sound) onAlert()
    }

    private fun tellWaiting() {
        val items = entries.values.sortedWith(newestFirst()).take(LISTED).map { entry ->
            val (kind, text) = when (entry) {
                is Finished -> AlertKind.Message to entry.text
                is Blocked -> when (val ask = entry.request.ask) {
                    is Ask.Permission -> AlertKind.Permission to ask.tool
                    is Ask.Questions -> AlertKind.Question to plain(asked(entry, ask).text)
                }
            }
            WaitingItem(entry.id, kind, entry.title, shorten(text, DETAIL_LIMIT).first)
        }
        tell(FromPhone.Waiting(items, entries.size))
    }

    private fun asked(entry: Blocked, ask: Ask.Questions): Question = ask.list[entry.answers.size.coerceAtMost(ask.list.lastIndex)]

    private fun alert(entry: Entry, sound: Boolean): FromPhone.Alert {
        val content = when (entry) {
            is Finished -> AlertAsk.Message(entry.chatId, entry.text)
            is Blocked -> content(entry)
        }
        return FromPhone.Alert(entry.id, entry.title, sound, content)
    }

    private fun content(entry: Blocked): AlertAsk {
        return when (val ask = entry.request.ask) {
            is Ask.Permission -> {
                // Exactly what would be allowed: no Markdown is taken out.
                val lines = ask.arguments.joinToString("\n") { (name, value) -> "$name : $value" }
                val (text, cut) = shorten(lines, TEXT_LIMIT)
                val (tool, toolCut) = shorten(ask.tool, LABEL_LIMIT)
                AlertAsk.Permission(tool, text, cut || toolCut)
            }
            is Ask.Questions -> {
                val question = asked(entry, ask)
                AlertAsk.Question(
                    index = entry.answers.size.coerceAtMost(ask.list.lastIndex),
                    count = ask.list.size,
                    text = shorten(plain(question.text), TEXT_LIMIT).first,
                    choices = question.options.take(CHOICES).map {
                        AlertChoice(
                            shorten(plain(it.label), LABEL_LIMIT).first,
                            shorten(plain(it.description), DETAIL_LIMIT).first,
                        )
                    },
                    other = question.other,
                )
            }
        }
    }

    /** The badge has this request, and what was listed to it with it. */
    private fun received(entry: Entry) {
        (entry.group + entry).filter(::current).forEach {
            it.received = true
            if (it is Blocked) {
                it.timer?.cancel()
                reached(it)
            }
        }
    }

    private fun reached(entry: Blocked) {
        if (!entry.reported) return
        entry.reported = false
        unreached(entry.chatId, false)
    }

    private fun remove(entry: Entry) {
        entries.remove(entry.chatId)
        if (entry !is Blocked) return
        entry.timer?.cancel()
        reached(entry)
    }

    private fun result(id: String, outcome: Outcome) = tell(FromPhone.AlertResult(id, outcome))

    private fun open(id: String) {
        val entry = byId(id)
        if (entry == null) {
            tell(FromPhone.AlertGone(id))
            tellWaiting()
            return
        }
        received(entry)
        tell(alert(entry, false))
    }

    private fun choose(message: ToPhone.Choose) {
        if (message.id in resolving) return
        val entry = byId(message.id) ?: return result(message.id, Outcome.AlreadyHandled)
        if (entry !is Blocked) return
        val ask = entry.request.ask as? Ask.Questions ?: return
        // The badge missed the next question: it is shown again.
        if (message.question != entry.answers.size) return tell(alert(entry, false))
        val option = ask.list[message.question].options.take(CHOICES).getOrNull(message.choice) ?: return
        received(entry)
        answer(entry, ask, Answer.Choice(message.choice, option)) { outcome -> outcome?.let { result(message.id, it) } }
    }

    private fun decide(id: String, allow: Boolean) {
        if (id in resolving) return
        val entry = byId(id) ?: return result(id, Outcome.AlreadyHandled)
        if (entry !is Blocked || entry.request.ask !is Ask.Permission) return
        received(entry)
        // What was not shown whole cannot be allowed.
        if (allow && (content(entry) as AlertAsk.Permission).cut) return result(id, Outcome.Failed)
        val reply = if (allow) Reply.Approve else Reply.Reject
        resolve(entry, reply, if (allow) Outcome.Allowed else Outcome.Refused) { result(id, it) }
    }

    private fun dictate(id: String, question: Int, text: String?, done: (Outcome?) -> Unit) {
        val entry = byId(id)
        if (entry == null || id in resolving) return done(Outcome.AlreadyHandled)
        val ask = (entry as? Blocked)?.request?.ask as? Ask.Questions ?: return done(Outcome.Failed)
        if (question != entry.answers.size) {
            // As for a choice: the badge missed the next question.
            tell(alert(entry, false))
            return done(null)
        }
        received(entry)
        if (text.isNullOrBlank()) return done(Outcome.NotUnderstood)
        val answer = heard(ask.list[question], text) ?: return done(Outcome.Choose)
        answer(entry, ask, answer, done)
    }

    /** The choice that was said, else the sentence itself when the question takes it, else the only choice named in it. */
    private fun heard(question: Question, text: String): Answer? {
        val said = spoken(text)
        val labels = question.options.map { spoken(it.label) }
        fun choice(index: Int) = Answer.Choice(index, question.options[index])
        val exact = labels.indexOf(said)
        if (said.isNotEmpty() && exact >= 0) return choice(exact)
        if (question.other) return Answer.Other(text.trim())
        val named = labels.indices.filter { labels[it].isNotEmpty() && " ${labels[it]} " in " $said " }
        return named.singleOrNull()?.let(::choice)
    }

    private fun spoken(text: String) = Normalizer.normalize(text, Normalizer.Form.NFD)
        .replace(ACCENTS, "").lowercase(Locale.ROOT).replace(SEPARATORS, " ").trim()

    /** Keeps the answer; the request is resolved once every question has one. */
    private fun answer(entry: Blocked, ask: Ask.Questions, answer: Answer, done: (Outcome?) -> Unit) {
        entry.answers += answer
        if (entry.answers.size < ask.list.size) {
            tell(alert(entry, false))
            tellWaiting()
            done(null)
            return
        }
        val values = ask.list.indices.associate { ask.list[it].id to entry.answers[it] }
        resolve(entry, Reply.Answers(values), Outcome.Sent, done)
    }

    /** Sent once. When it fails the request goes on waiting, and nothing sends it again by itself. */
    private fun resolve(entry: Blocked, reply: Reply, success: Outcome, done: (Outcome) -> Unit) {
        resolving += entry.id
        own.launch {
            var gone = false
            val outcome = try {
                if (web.resolve(entry.request, reply)) success else Outcome.AlreadyHandled
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (_: ServerUnreachable) {
                Outcome.NoNetwork
            } catch (_: SessionExpired) {
                Outcome.SessionExpired
            } catch (error: Exception) {
                gone = error is ServerError && error.meansNoChat()
                Outcome.Failed
            }
            post {
                resolved(entry, outcome, success, done)
                if (gone && current(entry)) forgetIfDeleted(entry)
            }
        }
    }

    private fun resolved(entry: Blocked, outcome: Outcome, success: Outcome, done: (Outcome) -> Unit) {
        resolving -= entry.id
        done(outcome)
        if (outcome != success && outcome != Outcome.AlreadyHandled) {
            // The last question is asked again.
            if (entry.request.ask is Ask.Questions) entry.answers.removeAt(entry.answers.lastIndex)
            return
        }
        settled += entry.request.key
        if (current(entry)) {
            remove(entry)
            if (outcome == Outcome.AlreadyHandled) tell(FromPhone.AlertGone(entry.id))
            tellWaiting()
        }
        // Another request may follow.
        read(entry.chatId)
    }

    private fun titled(raw: String?) =
        shorten(raw.orEmpty().takeUnless { it.isBlank() || it == NEW_TITLE } ?: NEW_CONVERSATION, TITLE_LIMIT).first

    private suspend fun <T> attempt(read: suspend () -> T): T? = try {
        read()
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (_: Exception) {
        null
    }
}
