package top.supergeoff.badgeessai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LinkStateTest {
    @Test
    fun `the stopped link says what is missing`() {
        assertEquals("Aucun badge", linkState("Liaison arrêtée", associated = false, repair = false).label)
        assertEquals("Arrêtée", linkState("Liaison arrêtée", associated = true, repair = false).label)
        assertEquals(LinkState("À associer", Tone.DANGER), linkState("Liaison arrêtée", associated = true, repair = true))
    }

    @Test
    fun `a new association hides the repair pill`() {
        assertEquals("Recherche…", linkState("Recherche du badge…", associated = true, repair = true).label)
    }

    @Test
    fun `a linked badge needs no notice`() {
        val state = linkState("Badge relié", associated = true, repair = false)
        assertEquals(Tone.SUCCESS, state.tone)
        assertNull(state.notice)
    }

    @Test
    fun `the pairing code and an unknown failure are shown in full`() {
        val code = linkState("Tape le code à six chiffres lu sur l'ordinateur", associated = false, repair = false)
        assertEquals("Tape le code à six chiffres lu sur l'ordinateur.", code.notice)
        val failure = linkState("Association échouée (133)", associated = false, repair = false)
        assertEquals(LinkState("Aucun badge", Tone.NEUTRAL, "Association échouée (133).", Tone.DANGER), failure)
    }
}
