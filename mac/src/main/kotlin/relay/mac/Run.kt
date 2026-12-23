package relay.mac

import java.net.BindException
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.util.UUID
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import relay.Phone
import relay.Talk
import relay.account.Session
import relay.account.SessionExpired
import relay.account.SessionStore
import relay.call.Auth
import relay.call.Call
import relay.call.CallEvent
import relay.call.Conversation
import relay.call.SeveralModels
import relay.call.SocketBridge
import relay.webui.WebUi

internal const val PORT = 8766
/** What the badge shows as the name of its phone. */
private const val PHONE_NAME = "Mac"

/** What `relais` takes from outside: a test gives another port and no sound. */
internal class Relay(
    val port: Int,
    val stop: CompletableDeferred<Unit>,
    val line: () -> AudioLine?,
    val output: () -> Boolean = { true },
    val onServer: (Server) -> Unit = {},
    /** Monotonic milliseconds, for the delays of the phone. */
    val ticks: () -> Long = { System.nanoTime() / 1_000_000 },
)

private fun unexpected(failure: Throwable) = "Erreur inattendue (${failure.javaClass.simpleName})."

/** The class alone: a message often names the server. */
internal fun classOnly(out: (String) -> Unit) = CoroutineExceptionHandler { _, failure -> out(unexpected(failure)) }

/** Checks the session, then gives the model of the settings or the default one. Null when there is none. */
private suspend fun chooseModel(session: Session, web: WebUi, settings: Settings, out: (String) -> Unit): String? {
    session.accountName()
    val wanted = settings.model
    if (wanted != null) {
        if (wanted in web.models(choose = false).listed) return wanted
        out("Attention : le modèle $wanted de reglages.json n'est pas dans la liste du serveur.")
    }
    return web.models().chosen
}

/** Runs until [Relay.stop], then closes the link, the call and the sound. */
internal suspend fun relay(
    relay: Relay,
    stored: SessionStore,
    http: OkHttpClient,
    clock: Clock,
    settings: Settings,
    out: (String) -> Unit,
): Int {
    val journal = Journal(clock, out)
    // The session forgets itself when the server no longer accepts it.
    val store = object : SessionStore by stored {
        override fun clear() {
            stored.clear()
            journal.expired()
        }
    }
    val session = Session(store, http, clock)
    val web = WebUi(session, http, clock, { UUID.randomUUID().toString() })
    // Apart from this coroutine: a stop does not wait for a server that does not answer.
    val start = CoroutineScope(Dispatchers.IO).async { runCatching { chooseModel(session, web, settings, out) } }
    val started = select {
        relay.stop.onAwait { null }
        start.onAwait { it }
    }
    if (started == null) {
        start.cancel()
        http.dispatcher.cancelAll()
        return 0
    }
    val model = started.getOrThrow() ?: run {
        out("Aucun modèle utilisable sans machine sur ce compte. Choisissez-en un dans reglages.json.")
        return 1
    }

    // One thread at a time, as the phone and the call were tested.
    val scope = CoroutineScope(Dispatchers.Default.limitedParallelism(1) + SupervisorJob() + classOnly(out))
    val previous = Thread.getDefaultUncaughtExceptionHandler()
    Thread.setDefaultUncaughtExceptionHandler { _, failure -> out(unexpected(failure)) }
    var broken = false
    val speaker = MacSpeaker(relay.line, present = relay.output)
    var talk: Talk? = null
    var server: Server? = null
    try {
        speaker.start()
        var accessEnds: Instant? = null
        val phone = Phone(
            scope,
            { sound, listener ->
                lateinit var conversation: Conversation
                val call = Call(
                    scope,
                    clock,
                    { SocketBridge(http) },
                    {
                        val token = session.token(5.minutes)
                        // A passing read error only delays the renewal of the call.
                        accessEnds = runCatching { store.load()?.let { Instant.ofEpochSecond(it.expiresAt) } }.getOrNull()
                        val chatId = conversation.chatId
                        val target = web.callTarget(chatId, model) ?: throw SeveralModels()
                        Auth(session.server(), token, target.model, chatId, target.machine)
                    },
                    { conversation.context() },
                )
                conversation = Conversation(scope, call, web, sound, { model }, { UUID.randomUUID().toString() }) {
                    journal.call(it)
                    if (it is CallEvent.Closed && it.cause is SessionExpired) journal.expired()
                    listener(it)
                }
                Talk(call, conversation).also { talk = it }
            },
            web,
            speaker,
            clock,
            ZoneId.systemDefault(),
            PHONE_NAME,
            relay.ticks,
            settings.idleSeconds.seconds,
            { accessEnds },
        )
        val local = Server(relay.port, phone.link(), journal, onBroken = {
            out("La liaison locale est en panne (${it.javaClass.simpleName}). Relancez le relais.")
            broken = true
            relay.stop.complete(Unit)
        })
        try {
            local.start()
        } catch (_: BindException) {
            out("Le port ${relay.port} est déjà pris. Arrêtez le programme qui l'utilise, puis recommencez.")
            return 1
        }
        server = local
        relay.onServer(local)
        scope.launch { phone.messages.collect(local::send) }
        out("Relais prêt. Ouvrez la page du simulateur : $PAGE_ORIGIN")
        relay.stop.await()
        return if (broken) 1 else 0
    } finally {
        server?.stop()
        withTimeoutOrNull(6.seconds) { talk?.conversation?.close() }
        speaker.close()
        scope.cancel()
        Thread.setDefaultUncaughtExceptionHandler(previous)
    }
}
