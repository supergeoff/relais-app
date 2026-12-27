package relay

import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.util.UUID
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.CoroutineScope
import okhttp3.OkHttpClient
import relay.account.Session
import relay.account.SessionStore
import relay.call.Auth
import relay.call.Call
import relay.call.CallEvent
import relay.call.Conversation
import relay.call.SeveralModels
import relay.call.SocketBridge
import relay.call.Speaker
import relay.webui.WebUi

/** The most recent Open WebUI that the hosts were tried with. */
const val SUPPORTED_VERSION = "0.14.3"

fun isNewer(version: String): Boolean {
    fun parts(text: String) = text.split('.').map { part -> part.takeWhile(Char::isDigit).toIntOrNull() ?: 0 }
    val given = parts(version)
    val supported = parts(SUPPORTED_VERSION)
    for (index in 0 until maxOf(given.size, supported.size)) {
        val difference = given.getOrElse(index) { 0 } - supported.getOrElse(index) { 0 }
        if (difference != 0) return difference > 0
    }
    return false
}

/** The phone and the call behind it. */
class Host(val phone: Phone, val talk: Talk) {
    /** To follow the signals of the server with [Alerts.follow]. */
    val alerts get() = phone.alerts
}

/**
 * Builds the phone of a host, the Mac or Android. [onApproval] is told the chat that waits for an approval,
 * even when the badge is away or elsewhere. [onCall] sees each event of the call before the phone,
 * on the coroutine of the conversation. [store] is that of [session]. [onCue] is that of [Phone].
 * [seen], [audible] and [unreached] are those of [Alerts].
 */
fun host(
    scope: CoroutineScope,
    session: Session,
    store: SessionStore,
    web: WebUi,
    http: OkHttpClient,
    clock: Clock,
    speaker: Speaker,
    name: String,
    model: suspend () -> String,
    idleAfter: () -> Duration,
    ticks: () -> Long,
    onCue: (Cue) -> Unit = {},
    seen: Seen = object : Seen {
        override var at: Long? = null
    },
    audible: () -> Boolean = { true },
    unreached: (chatId: String, on: Boolean) -> Unit = { _, _ -> },
    onApproval: (String) -> Unit = {},
    onCall: (CallEvent) -> Unit = {},
): Host {
    var accessEnds: Instant? = null
    lateinit var talk: Talk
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
                    val target = web.callTarget(chatId, model()) ?: throw SeveralModels()
                    Auth(session.server(), token, target.model, chatId, target.machine)
                },
                { conversation.context() },
            )
            conversation = Conversation(
                scope, call, web, sound, model, { UUID.randomUUID().toString() }, onApproval = onApproval,
            ) {
                onCall(it)
                listener(it)
            }
            Talk(call, conversation).also { talk = it }
        },
        web,
        speaker,
        clock,
        ZoneId.systemDefault(),
        name,
        ticks,
        idleAfter,
        { accessEnds },
        onCue,
    ) { tell, talking, onAlert -> Alerts(scope, web, clock, tell, talking, audible, unreached, onAlert, seen) }
    return Host(phone, talk)
}
