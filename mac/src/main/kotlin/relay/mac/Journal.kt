package relay.mac

import java.time.Clock
import java.util.Locale
import relay.call.CallEvent
import relay.link.FromPhone
import relay.link.ToPhone

internal const val SIGN_IN_AGAIN =
    "La session n'est plus valable. Arrêtez le relais (Ctrl-C), lancez : badge-relais connexion <adresse>, " +
        "puis relancez-le."

/**
 * One line for each event worth it. Only kinds, durations and failure categories: never a text of a
 * conversation, a title, an address or a token.
 */
class Journal(private val clock: Clock, private val out: (String) -> Unit) {
    private var openedAt: Long? = null
    private var sentAt: Long? = null
    private var turn: UInt? = null
    private var voice = 0L
    private var saidExpired = false

    fun page() = out("Page reliée.")

    @Synchronized
    fun received(message: ToPhone) {
        if (message is ToPhone.Start) {
            turn = message.turn
            voice = 0
        }
        if (message is ToPhone.Send) sentAt = clock.millis()
    }

    /** PCM 16 bit mono at 16 kHz. */
    @Synchronized
    fun audio(turn: Int, bytes: Int) {
        if (turn.toUInt() == this.turn) voice += bytes
    }

    @Synchronized
    fun sent(message: FromPhone) {
        when (message) {
            is FromPhone.Understood -> out("Question comprise (${seconds(voice / 32)}).")
            is FromPhone.Answer -> out("Réponse reçue${delay()}.")
            is FromPhone.Failed -> out("Échec : ${message.failure.wireName}.")
            else -> Unit
        }
    }

    private fun delay() = sentAt?.let { " en ${seconds(clock.millis() - it)}" }.orEmpty()

    @Synchronized
    fun call(event: CallEvent) {
        when (event) {
            is CallEvent.Opened -> {
                openedAt = clock.millis()
                saidExpired = false
                out("Appel ouvert.")
            }
            is CallEvent.Closed -> {
                val after = openedAt?.let { " après ${seconds(clock.millis() - it)}" }.orEmpty()
                openedAt = null
                out("Appel fermé$after${event.cause?.let { " : " + describe(it) }.orEmpty()}.")
            }
            else -> Unit
        }
    }

    /** Several parts of the relay learn that the session ended: it is said once, until a call opens again. */
    @Synchronized
    fun expired() {
        if (!saidExpired) out(SIGN_IN_AGAIN)
        saidExpired = true
    }

    private fun seconds(millis: Long) = String.format(Locale.FRANCE, "%.1f s", millis / 1000.0)
}
