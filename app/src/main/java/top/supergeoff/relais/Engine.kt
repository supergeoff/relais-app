package top.supergeoff.relais

import java.time.Clock
import java.util.UUID
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import relay.Cue
import relay.Host
import relay.Phone
import relay.Seen
import relay.Told
import relay.account.ServerError
import relay.account.ServerUnreachable
import relay.account.Session
import relay.account.SessionExpired
import relay.account.SessionStore
import relay.account.SignIn
import relay.account.SignInFailed
import relay.account.Stored
import relay.account.revoke
import relay.call.CallEvent
import relay.call.Speaker
import relay.host
import relay.link.FromPhone
import relay.link.ToPhone
import relay.webui.Live
import relay.webui.LiveEvent
import relay.webui.WebUi
import relay.Link as PhoneLink

private val CLOSING = 6.seconds

/** Where the phone sends what the badge shows. Called on the thread of the engine. */
fun interface Badge {
    fun send(message: FromPhone)

    /** Another badge took its place. Called on the thread of the engine. */
    fun replaced() {}
}

/** One link of a badge, given by [Engine.take]: what comes through an older one is ignored. */
class Link internal constructor()

sealed interface Account {
    data object None : Account

    /** The approval page at [url] waits for an answer. */
    data class Waiting(val url: String) : Account

    /** [name] is empty while the server could not tell it. */
    data class In(val name: String, val server: String) : Account

    data object Expired : Account
}

/** What the user is to be told, even with the app closed. */
sealed interface Notice {
    /** [told] is null for an approval that a call asked for, whose content is not known. */
    data class Alert(val url: String, val told: Told?) : Notice

    /** The notice of [url] is not needed any more. */
    data class Gone(val url: String) : Notice

    /** No notice of a chat is needed any more: their account was left. */
    data object Cleared : Notice
}

/** The account has no model that a call can use. */
private class NoModel : Exception("no model")

/**
 * The relay inside the app: the account, the call and the conversation. One coroutine owns the state,
 * through its queue, so every method may be called from any thread. The dispatcher of [scope] must run
 * one thing at a time, as the phone and the call were tested.
 *
 * [attach] receives each new phone before it serves, and [callEnded] is told the end of each call: both are
 * called on the thread of the engine, as [onCue], which is that of [Phone]. [onLive] is that of [Live],
 * called from any thread. [audible] is false when the phone must not be disturbed.
 */
class Engine(
    private val scope: CoroutineScope,
    private val http: OkHttpClient,
    private val clock: Clock,
    private val store: SessionStore,
    private val settings: Settings,
    private val speaker: Speaker,
    private val attach: (Phone) -> Unit = {},
    private val callEnded: () -> Unit = {},
    private val onCue: (Cue) -> Unit = {},
    /** Monotonic milliseconds, for the delays of the phone. */
    private val ticks: () -> Long = { System.nanoTime() / 1_000_000 },
    private val phoneName: String = "Téléphone",
    private val audible: () -> Boolean = { true },
    private val onLive: (LiveEvent) -> Unit = {},
) {
    /** Guards [generation], [attempt], [real] and the writes of [store], which also come from other threads. */
    private val lock = Any()

    /** Changes with the account: the session of an earlier one reads and writes nothing any more. */
    private var generation = 0

    /** Whether the account just signed in may be another one than that of [Settings.alertsSeen]. */
    @Volatile
    private var unconfirmed = false

    /** The link of the badge that is there, which is never a trial. */
    private var real: Link? = null

    /** The sign-in under way: an older one saves nothing. */
    private var attempt = 0

    /** The session of one [Host]. */
    private inner class Guarded(val of: Int) : SessionStore {
        override fun load(): Stored? = synchronized(lock) { if (of == generation) store.load() else null }

        override fun save(value: Stored) = synchronized(lock) { if (of == generation) store.save(value) }

        /** The session forgets itself when the server no longer accepts it. */
        override fun clear() {
            synchronized(lock) {
                if (of != generation) return
                store.clear()
            }
            post { expired(of) }
        }
    }

    private inner class Current(val of: Int) {
        val scope = CoroutineScope(this@Engine.scope.coroutineContext + SupervisorJob(this@Engine.scope.coroutineContext.job))
        private val guarded = Guarded(of)
        val session = Session(guarded, http, clock)
        val web = WebUi(session, http, clock, { UUID.randomUUID().toString() })
        private var found: String? = null
        val host: Host = host(
            scope,
            session,
            guarded,
            web,
            http,
            clock,
            speaker,
            phoneName,
            ::model,
            { settings.idleSeconds.seconds },
            ticks,
            onCue = onCue,
            seen = seen(of),
            audible = audible,
            notify = { chat, told ->
                post { notice(of, chat) { url -> if (told == null) Notice.Gone(url) else Notice.Alert(url, told) } }
            },
            // Once joined, the alerts tell what waits.
            onApproval = { chat -> post { if (!joined) notice(of, chat) { Notice.Alert(it, null) } } },
            onCall = ::onCall,
        )

        private suspend fun model(): String = settings.model ?: found
            ?: web.models().chosen?.also { found = it }
            ?: throw NoModel()

        private fun onCall(event: CallEvent) {
            // An earlier account may still close its call.
            if (this === current && (event is CallEvent.Opened || event is CallEvent.Closed)) {
                open.value = event is CallEvent.Opened
            }
            if (event !is CallEvent.Closed) return
            // After the conversation has silenced the voice of this call.
            post(callEnded)
            if (event.cause is SessionExpired) post { expired(of) }
        }
    }

    private fun seen(of: Int): Seen {
        // A phone built without an account takes over a badge too: it must not date what was forgotten.
        val signed = base is Account.In
        return object : Seen {
            override var at: Long?
                get() = if (unconfirmed) null else settings.alertsSeen
                set(value) = synchronized(lock) {
                    if (signed && !unconfirmed && of == generation && value != settings.alertsSeen) settings.alertsSeen = value
                }
        }
    }

    /** One following of the signals of the server. */
    private class Running(val of: Current) {
        lateinit var signals: Live
        lateinit var job: Job
    }

    private class Served(val link: Link, val badge: Badge, val sessionId: String, val trial: Boolean) {
        lateinit var phone: PhoneLink

        /** Nothing leaves before the `link` of the phone: what it queued for an earlier badge is dropped. */
        var linked = false
    }

    private val inbox = Channel<() -> Unit>(Channel.UNLIMITED)
    private val state = MutableStateFlow(stored())
    private val serverVersion = MutableStateFlow<String?>(null)
    private val called = MutableStateFlow(settings.calledVersion)
    private val notices = MutableSharedFlow<Notice>(extraBufferCapacity = 64)
    private val failure = MutableStateFlow<String?>(null)

    val account: StateFlow<Account> = state
    val version: StateFlow<String?> = serverVersion

    /** [Settings.calledVersion], for the screen to follow it. */
    val calledVersion: StateFlow<String?> = called
    val events: SharedFlow<Notice> = notices

    /** Why the last sign-in failed, as said to the user. */
    val signInError: StateFlow<String?> = failure

    /** The account, without what [state] shows while a sign-in waits. */
    private var base = state.value
    private var waiting: String? = null
    private var signingIn: Job? = null
    private var served: Served? = null
    private lateinit var current: Current

    /** Whether the user wants a badge to be told. */
    private var watching = false
    @Volatile private var running: Running? = null
    /** The following that was stopped last: the next one waits for its end. */
    private var stopped: Job? = null
    private val followed = MutableStateFlow(false)
    private val open = MutableStateFlow(false)
    private val pendingDelays = MutableStateFlow(0)
    private var delaysJob: Job? = null

    /** Whether a voice call is open. */
    val calling: StateFlow<Boolean> = open

    /** Whether the signals of the server are followed. */
    val live: StateFlow<Boolean> = followed

    /** The delays running in the alerts, as [relay.Alerts.delays]. */
    val delays: StateFlow<Int> = pendingDelays

    /** Whether the account is joined on the server. */
    @Volatile var joined = false
        private set

    init {
        build()
        scope.launch {
            for (action in inbox) {
                try {
                    action()
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (_: Exception) {
                    // One action that fails must not stop the engine.
                }
            }
        }
    }

    private fun post(action: () -> Unit) {
        inbox.trySend(action)
    }

    /** Read without network. A session that cannot be read is not a missing one. */
    private fun stored(): Account {
        val read = runCatching { store.load() }
        val name = settings.account
        val session = read.getOrNull()
        return when {
            session != null -> Account.In(name.orEmpty(), session.server)
            name == null -> Account.None
            read.isFailure -> Account.In(name, settings.server.orEmpty())
            else -> Account.Expired
        }
    }

    private fun publish() {
        state.value = waiting?.let(Account::Waiting) ?: base
    }

    /** A new phone for the current account. It takes over the badge; the earlier one is closed. */
    private fun build() {
        val old = if (::current.isInitialized) current else null
        val next = Current(synchronized(lock) { generation })
        current = next
        open.value = false
        serverVersion.value = null
        // A replay of the earlier phone would go on.
        if (old != null) speaker.stop()
        attach(next.host.phone)
        next.scope.launch { next.host.phone.messages.collect { deliver(next, it) } }
        served?.let {
            // Nothing more comes of what was asked before: the badge leaves its wait with the link.
            if (old != null) runCatching { it.badge.send(FromPhone.Link(false)) }
            it.linked = false
            it.phone = next.host.phone.connected(it.sessionId, it.trial)
        }
        delaysJob?.cancel()
        pendingDelays.value = 0
        delaysJob = next.scope.launch { next.host.alerts.delays.collect { pendingDelays.value = it } }
        tune()
        old?.let(::close)
    }

    /** Follows the signals of the server while there is an account and a badge to tell. */
    private fun tune() {
        val wanted = watching && base is Account.In
        if (running?.let { !wanted || it.of !== current } == true) stopFollowing()
        if (wanted && running == null) follow()
        followed.value = running != null
    }

    private fun stopFollowing() {
        val old = running ?: return
        running = null
        joined = false
        old.job.cancel()
        stopped = old.job
    }

    @OptIn(DelicateCoroutinesApi::class)
    private fun follow() {
        val of = current
        val run = Running(of)
        val before = stopped
        run.signals = Live(of.session, http, ticks)
        running = run
        // Atomic: cancelled before it began, it still waits, so that the next one waits for both.
        run.job = of.scope.launch(Dispatchers.IO, CoroutineStart.ATOMIC) {
            withContext(NonCancellable) { before?.join() }
            ensureActive()
            try {
                of.host.alerts.follow(run.signals.events { heard(run, it) })
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (_: SessionExpired) {
                post { expired(of.of) }
            } catch (_: Exception) {
                // Started again by [checkLive].
            }
        }
    }

    private fun heard(run: Running, event: LiveEvent) {
        if (running !== run) return
        joined = event != LiveEvent.Lost
        onLive(event)
    }

    private fun restart() {
        stopFollowing()
        follow()
    }

    /** Whether a badge is wanted: the signals of the server are then followed for it. */
    fun watch(on: Boolean) = post {
        watching = on
        tune()
    }

    /** The network came back, or changed: the connection is made again. */
    fun networkBack() = post { if (running != null) restart() }

    /** For a device that wakes up: see [Live.check]. */
    fun checkLive() = post { check() }

    private fun check() {
        val run = running ?: return
        if (run.job.isCompleted) restart() else run.signals.check()
    }

    private fun close(old: Current) {
        // Its messages are not collected any more: the check in [deliver] drops them.
        old.scope.launch {
            try {
                withTimeoutOrNull(CLOSING) {
                    old.host.talk.conversation.close()
                    // A take queued meanwhile may have opened another call.
                    old.host.talk.call.close()
                }
            } finally {
                old.scope.cancel()
            }
        }
    }

    private fun deliver(from: Current, message: FromPhone) {
        if (from !== current) return
        if (message is FromPhone.Answer) answered(from)
        val to = served ?: return
        if (message is FromPhone.Link) to.linked = true
        if (!to.linked) return
        // A badge that fails must not end the delivery.
        runCatching { to.badge.send(message) }
    }

    /** Asked now: the server may have changed since its version was last read. */
    private fun answered(of: Current) {
        scope.launch {
            try {
                val version = of.session.serverVersion()
                if (of !== current) return@launch
                settings.calledVersion = version
                serverVersion.value = version
                called.value = version
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (_: Exception) {
                // Asked again after the next answer.
            }
        }
    }

    /** The chats of an account that was left are not notified. */
    private fun notice(of: Int, chat: String, build: (url: String) -> Notice) {
        val server = synchronized(lock) {
            if (of == generation) runCatching { store.load()?.server }.getOrNull() else null
        } ?: return
        notices.tryEmit(build("$server/c/$chat"))
    }

    /** Told once: afterwards the account is no longer [Account.In]. */
    private fun expired(of: Int) {
        if (of != synchronized(lock) { generation } || base !is Account.In) return
        base = Account.Expired
        publish()
        tune()
    }

    /** Opens a sign-in: [account] is [Account.Waiting] until it is approved, cancelled or refused. */
    fun signIn(address: String) {
        // At once: the screen must not take the error of the last attempt for that of this one.
        failure.value = null
        post { start(address) }
    }

    private fun start(address: String) {
        stopSigningIn()
        publish()
        failure.value = null
        val mine = synchronized(lock) { attempt }
        signingIn = scope.launch {
            try {
                // Not interrupted: a socket opened at the very moment of a cancellation would stay open.
                val request = withContext(NonCancellable) { SignIn(http, clock).begin(address, "RELAIS", "dans RELAIS") }
                request.use {
                    ensureActive()
                    waiting = it.url
                    publish()
                    it.await { new -> save(mine, new) }
                }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (error: Exception) {
                if (synchronized(lock) { attempt } == mine) {
                    failure.value = said(error)
                    waiting = null
                    publish()
                }
            }
        }
    }

    /** On the thread of the sign-in, before the browser is told that it succeeded. */
    private fun save(mine: Int, new: Stored) = synchronized(lock) {
        // Cancelled meanwhile: the new session is then revoked.
        check(mine == attempt)
        val previous = runCatching { store.load() }.getOrNull()
        store.save(new)
        val saved = ++generation
        // Queued here: a cancellation that comes now does not lose a saved session.
        post { signedIn(mine, saved, new, previous) }
    }

    private fun signedIn(mine: Int, saved: Int, new: Stored, previous: Stored?) {
        previous?.let(::revokeLater)
        notices.tryEmit(Notice.Cleared)
        // Signed out since it was saved.
        if (synchronized(lock) { generation } != saved) return
        // The models of one server mean nothing on another.
        val before = previous?.server ?: settings.server
        val moved = before != null && before != new.server
        if (moved) {
            settings.model = null
            settings.alertsSeen = null
        }
        settings.server = new.server
        // The name of before stays until the server tells the new one, which is compared with it.
        if (moved || settings.account == null) settings.account = ""
        base = Account.In("", new.server)
        unconfirmed = !moved && !settings.account.isNullOrEmpty()
        build()
        val host = current
        scope.launch {
            fetch(host)
            if (synchronized(lock) { attempt } == mine) {
                waiting = null
                publish()
            }
        }
    }

    /** The name and the version of the server, as far as it answers. */
    private suspend fun fetch(of: Current) {
        try {
            val name = of.session.accountName()
            // An account that expired stays so until the next sign-in.
            if (of !== current || base !is Account.In) return
            // A model chosen with another account may not exist for this one, and its last look is not ours.
            val other = !settings.account.isNullOrEmpty() && settings.account != name
            if (other) {
                settings.model = null
                settings.alertsSeen = null
            }
            settings.account = name
            if (unconfirmed) {
                unconfirmed = false
                // Joined again: the date left alone meanwhile is now read and written.
                post { if (running != null) restart() }
            }
            base = Account.In(name, of.session.server())
            if (waiting == null) publish()
            val version = of.session.serverVersion()
            if (of === current) serverVersion.value = version
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: SessionExpired) {
            expired(of.of)
        } catch (_: Exception) {
            // Asked again by [refresh].
        }
    }

    /** Asks the server for the name and the version, for the page of the account. */
    fun refresh() = post {
        val of = current
        if (base is Account.In) scope.launch { fetch(of) }
    }

    fun cancelSignIn() = post {
        stopSigningIn()
        publish()
    }

    private fun stopSigningIn() {
        synchronized(lock) { attempt++ }
        signingIn?.cancel()
        signingIn = null
        waiting = null
    }

    fun signOut() = post {
        stopSigningIn()
        failure.value = null
        val previous = synchronized(lock) {
            val session = runCatching { store.load() }.getOrNull()
            generation++
            runCatching { store.clear() }
            session
        }
        settings.account = null
        settings.model = null
        settings.alertsSeen = null
        base = Account.None
        notices.tryEmit(Notice.Cleared)
        publish()
        build()
        previous?.let(::revokeLater)
    }

    private fun revokeLater(session: Stored) {
        scope.launch { revoke(session, http, clock) }
    }

    /** The models that a call can use. Throws what [WebUi.models] throws. */
    suspend fun models(): List<String> = scope.async {
        val of = current
        try {
            of.web.models(choose = false).usable
        } catch (expiry: SessionExpired) {
            expired(of.of)
            throw expiry
        }
    }.await()

    /** The badge is there. The newest one replaces the other. */
    fun take(badge: Badge, sessionId: String): Link = synchronized(lock) {
        Link().also {
            real = it
            serve(it, badge, sessionId)
        }
    }

    /** As [take], for a trial without the badge: null while the badge is there. */
    fun borrow(badge: Badge, sessionId: String): Link? = synchronized(lock) {
        if (real != null) null else Link().also { serve(it, badge, sessionId, trial = true) }
    }

    private fun serve(link: Link, badge: Badge, sessionId: String, trial: Boolean = false) = post {
        runCatching { served?.badge?.replaced() }
        val taken = Served(link, badge, sessionId, trial)
        served = taken
        taken.phone = current.host.phone.connected(sessionId, trial)
        if (!trial) check()
    }

    private fun serving(link: Link) = served?.takeIf { it.link === link }

    fun leave(link: Link) {
        synchronized(lock) { if (real === link) real = null }
        post {
            val left = serving(link) ?: return@post
            served = null
            current.host.phone.lost(left.phone)
        }
    }

    fun receive(link: Link, message: ToPhone) = post {
        // The badge never chooses the output of the sound.
        if (message is ToPhone.Output) return@post
        serving(link)?.let { current.host.phone.receive(it.phone, message) }
    }

    /** The voice of the microphone, PCM 16 bit mono at 16 kHz. */
    fun audio(link: Link, turn: Int, pcm16k: ByteArray) {
        val copy = pcm16k.copyOf()
        post { serving(link)?.let { current.host.phone.audio(it.phone, turn, copy) } }
    }

    private fun said(error: Exception) = when (error) {
        is SignInFailed -> when (error.reason) {
            SignInFailed.Reason.BAD_ADDRESS -> "Adresse refusée : elle doit commencer par https://"
            SignInFailed.Reason.REFUSED -> "La connexion a été refusée. Recommence."
            SignInFailed.Reason.TIMED_OUT -> "Aucune approbation reçue en 10 minutes. Recommence."
            SignInFailed.Reason.NOT_SAVED -> "La session n'a pas pu être enregistrée sur ce téléphone. Recommence."
        }
        is ServerUnreachable -> "Le serveur ne répond pas. Réessaie plus tard."
        is ServerError -> "Le serveur a répondu de façon inattendue (HTTP ${error.status})."
        // The class alone: a message often names the server.
        else -> "Erreur inattendue (${error.javaClass.simpleName})."
    }
}
