package relay

import java.text.Normalizer
import java.time.Clock
import java.util.Locale
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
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
import relay.webui.Ask
import relay.webui.Change
import relay.webui.LiveEvent
import relay.webui.NEW_TITLE
import relay.webui.Question
import relay.webui.Reply
import relay.webui.WaitingRequest
import relay.webui.WebUi
import relay.webui.pendingRequest

/** The novelties of this long are announced by one alert. */
private val GROUP = 1.seconds
private val UNREACHED = 30.seconds
private val RETRY = 5.seconds
private const val CHOICES = 12
private const val LABEL_LIMIT = 80
private const val DETAIL_LIMIT = 160

private val ACCENTS = Regex("\\p{M}+")
private val SEPARATORS = Regex("[^\\p{L}\\p{N}]+")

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
) {
    /** A request that waits, as the badge knows it. */
    private class Entry(val number: Int, val request: WaitingRequest, var title: String, val updatedAt: Long) {
        val id = "a$number"
        val chatId get() = request.chatId
        /** To the first questions, in order. */
        val answers = mutableListOf<Answer>()
        var received = false
        var reported = false
        var timer: Job? = null
        /** Its rank among the alerts sent, 0 when it was only listed. */
        var alerted = 0
        /** What was listed to the badge with its alert. */
        var group = emptyList<Entry>()
    }

    private val own = CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext.job))
    private val inbox = Channel<() -> Unit>(Channel.UNLIMITED)

    /** By chat: a chat waits for one request at a time. */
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
    private var numbers = 0
    private var alerts = 0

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

    /** Until cancelled. */
    suspend fun follow(events: Flow<LiveEvent>) {
        events.collect { post { happened(it) } }
    }

    fun linked(on: Boolean) = post {
        if (!on) return@post
        tellWaiting()
        // Those still being grouped are about to be announced.
        val missed = entries.values.filter { !it.received && it !in fresh }
        val latest = missed.maxWithOrNull(compareBy<Entry>({ it.alerted }, { it.updatedAt }, { it.number }))
            ?: return@post
        latest.group = missed
        latest.alerted = ++alerts
        tell(alert(latest, audible()))
    }

    fun receive(message: ToPhone) = post {
        when (message) {
            is ToPhone.AlertReceived -> byId(message.id)?.let(::received)
            is ToPhone.OpenAlert -> open(message.id)
            is ToPhone.Choose -> choose(message)
            is ToPhone.Decide -> decide(message.id, message.allow)
            else -> Unit
        }
    }

    /**
     * What was dictated for this question; null when nothing was understood. Returns null when another
     * question follows: its `alert` is the reply.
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
            LiveEvent.Joined -> join(retry = true)
            LiveEvent.Lost -> Unit
            is LiveEvent.Changed -> when (event.change) {
                Change.BLOCKED -> {
                    retried += event.chatId
                    read(event.chatId)
                }
                Change.OUTPUT, Change.FINISHED, Change.FAILED ->
                    if (event.chatId in entries || event.chatId in reading) read(event.chatId)
                Change.READ -> Unit
            }
        }
    }

    private fun join(retry: Boolean) {
        own.launch {
            val waiting = attempt { web.waiting() }
            // Those known may have been handled meanwhile.
            post { (waiting.orEmpty() + entries.keys).distinct().forEach(::read) }
            if (waiting == null && retry) {
                delay(RETRY)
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
            post {
                reading -= chatId
                if (again.remove(chatId)) read(chatId)
                if (chat != null) {
                    apply(chatId, chat)
                    return@post
                }
                entries[chatId]?.let { if (gone) forgetIfDeleted(it) }
                if (retry) {
                    own.launch {
                        delay(RETRY)
                        post { read(chatId) }
                    }
                }
            }
        }
    }

    /** What a chat that was deleted answers, and also some refusals. */
    private fun ServerError.meansNoChat() = status == 401 || status == 404

    /** Removes the request once the server's list confirms that nothing waits in its chat. */
    private fun forgetIfDeleted(entry: Entry) {
        own.launch {
            val waiting = attempt { web.waiting() } ?: return@launch
            post {
                if (entry.chatId !in waiting && current(entry)) {
                    remove(entry)
                    tell(FromPhone.AlertGone(entry.id))
                    tellWaiting()
                }
            }
        }
    }

    private fun apply(chatId: String, chat: JsonObject) {
        val found = pendingRequest(chatId, chat)?.takeIf { it.key !in settled }
        val known = entries[chatId]
        val title = titled(chat.string("title"))
        if (known != null && found != null && known.request.key == found.key && content(known.request) == content(found)) {
            known.title = title
            return
        }
        if (known != null) {
            remove(known)
            tell(FromPhone.AlertGone(known.id))
        }
        if (found != null) add(Entry(++numbers, found, title, chat.long("updated_at") ?: 0))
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
        entry.timer = own.launch {
            delay(UNREACHED)
            post {
                if (current(entry) && !entry.received) {
                    entry.reported = true
                    unreached(entry.chatId, true)
                }
            }
        }
        if (grouping) return
        grouping = true
        own.launch {
            delay(GROUP)
            post(::announce)
        }
    }

    private fun current(entry: Entry) = entries[entry.chatId] === entry

    private fun byId(id: String) = entries.values.firstOrNull { it.id == id }

    private fun newestFirst() = compareByDescending<Entry> { it.updatedAt }.thenByDescending { it.number }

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
            when (val ask = entry.request.ask) {
                is Ask.Permission ->
                    WaitingItem(entry.id, AlertKind.Permission, entry.title, shorten(ask.tool, DETAIL_LIMIT).first)
                is Ask.Questions -> {
                    val text = shorten(plain(asked(entry, ask).text), DETAIL_LIMIT).first
                    WaitingItem(entry.id, AlertKind.Question, entry.title, text)
                }
            }
        }
        tell(FromPhone.Waiting(items, entries.size))
    }

    private fun asked(entry: Entry, ask: Ask.Questions): Question = ask.list[entry.answers.size.coerceAtMost(ask.list.lastIndex)]

    private fun alert(entry: Entry, sound: Boolean): FromPhone.Alert {
        val content = when (val ask = entry.request.ask) {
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
        return FromPhone.Alert(entry.id, entry.title, sound, content)
    }

    /** The badge has this request, and what was listed to it with it. */
    private fun received(entry: Entry) {
        (entry.group + entry).filter(::current).forEach {
            it.received = true
            it.timer?.cancel()
            reached(it)
        }
    }

    private fun reached(entry: Entry) {
        if (!entry.reported) return
        entry.reported = false
        unreached(entry.chatId, false)
    }

    private fun remove(entry: Entry) {
        entries.remove(entry.chatId)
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
        val ask = entry.request.ask as? Ask.Questions ?: return
        if (message.question != entry.answers.size) return
        val option = ask.list[message.question].options.take(CHOICES).getOrNull(message.choice) ?: return
        received(entry)
        answer(entry, ask, Answer.Choice(message.choice, option)) { outcome -> outcome?.let { result(message.id, it) } }
    }

    private fun decide(id: String, allow: Boolean) {
        if (id in resolving) return
        val entry = byId(id) ?: return result(id, Outcome.AlreadyHandled)
        if (entry.request.ask !is Ask.Permission) return
        received(entry)
        // What was not shown whole cannot be allowed.
        if (allow && (alert(entry, false).ask as AlertAsk.Permission).cut) return result(id, Outcome.Failed)
        val reply = if (allow) Reply.Approve else Reply.Reject
        resolve(entry, reply, if (allow) Outcome.Allowed else Outcome.Refused) { result(id, it) }
    }

    private fun dictate(id: String, question: Int, text: String?, done: (Outcome?) -> Unit) {
        val entry = byId(id)
        if (entry == null || id in resolving) return done(Outcome.AlreadyHandled)
        val ask = entry.request.ask as? Ask.Questions ?: return done(Outcome.Failed)
        if (question != entry.answers.size) return done(Outcome.AlreadyHandled)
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
    private fun answer(entry: Entry, ask: Ask.Questions, answer: Answer, done: (Outcome?) -> Unit) {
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
    private fun resolve(entry: Entry, reply: Reply, success: Outcome, done: (Outcome) -> Unit) {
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

    private fun resolved(entry: Entry, outcome: Outcome, success: Outcome, done: (Outcome) -> Unit) {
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
