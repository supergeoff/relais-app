package relay.mac

import kotlin.test.Test
import kotlin.test.assertEquals
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import relay.call.BridgeFailed
import relay.call.CallEvent
import relay.link.Conversation
import relay.link.Failure
import relay.link.FromPhone
import relay.link.Message
import relay.link.ToPhone

private class Hands(var now: Instant = Instant.ofEpochSecond(1_000_000)) : Clock() {
    override fun instant(): Instant = now
    override fun getZone(): ZoneId = ZoneOffset.UTC
    override fun withZone(zone: ZoneId): Clock = this
}

class JournalTest {
    private val clock = Hands()
    private val lines = mutableListOf<String>()
    private val journal = Journal(clock, lines::add)

    private fun later(millis: Long) {
        clock.now = clock.now.plusMillis(millis)
    }

    @Test
    fun eventsCarryDurationsAndCategoriesButNoText() {
        journal.page()
        journal.call(CallEvent.Opened("secret-model", "secret-voice"))
        journal.received(ToPhone.Start(1u))
        journal.audio(1, 48_000)
        journal.audio(1, 16_000)
        journal.received(ToPhone.Send(1u))
        later(400)
        journal.sent(FromPhone.Understood(1u, "secret question"))
        later(1_600)
        journal.sent(FromPhone.Answer(1u, "secret answer", false))
        journal.sent(FromPhone.Current("secret-id", "secret title"))
        journal.sent(FromPhone.Conversations(listOf(Conversation("secret-id", "secret title", "Hier"))))
        journal.sent(FromPhone.Messages(listOf(Message(true, "secret"))))
        journal.call(CallEvent.Said("r", "i", "secret speech"))
        journal.sent(FromPhone.Failed(2u, Failure.NoNetwork))
        later(3_000)
        journal.call(CallEvent.Closed(java.io.IOException("secret.example")))
        journal.call(CallEvent.Closed(BridgeFailed(1006)))
        assertEquals(
            listOf(
                "Page reliée.",
                "Appel ouvert.",
                "Question comprise (2,0 s).",
                "Réponse reçue en 2,0 s.",
                "Échec : no_network.",
                "Appel fermé après 5,0 s : IOException.",
                "Appel fermé : BridgeFailed, code 1006.",
            ),
            lines,
        )
    }

    @Test
    fun anExpiredSessionSaysHowToSignInAgain() {
        journal.expired()
        assertEquals(1, lines.size)
        assert("badge-relais connexion <adresse>" in lines[0])
    }
}
