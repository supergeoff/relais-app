package top.supergeoff.relais

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import relay.Told
import relay.link.AlertKind
import top.supergeoff.relais.ui.Tone

class StatusTest {
    private val settings = Settings(MemoryPreferences())
    private val account = Account.In("Ann", "https://webui.example.test")

    private fun needed(account: Account = this.account, trial: TrialState = TrialState.Idle) =
        needed(settings, account, trial)

    @Test
    fun theServiceRunsWhileTheBrowserIsOpen() {
        assertTrue(needed(Account.Waiting("https://webui.example.test/auth")))
    }

    @Test
    fun theServiceRunsDuringATrial() {
        assertTrue(needed(trial = TrialState.Talking(0)))
        assertTrue(needed(trial = TrialState.Thinking))
        assertTrue(needed(trial = TrialState.Waiting))
    }

    @Test
    fun theServiceRunsWhileTheVoiceOfATrialPlaysOrIsAboutTo() {
        val done = TrialState.Done("a", 0, "b", 0)
        assertTrue(needed(settings, account, done, voicing = true))
        assertFalse(needed(settings, account, done, voicing = false))
    }

    @Test
    fun theServiceRunsForAnAssociatedBadge() {
        settings.badge = "badge address"
        assertTrue(needed())
        assertTrue(needed(Account.Expired))
    }

    @Test
    fun theServiceStopsWithNothingToDo() {
        assertFalse(needed())
        assertFalse(needed(Account.None, TrialState.Done("a", 0, "b", 0)))
        assertFalse(needed(trial = TrialState.Failed("x")))
        settings.badge = "badge address"
        settings.linkOn = false
        assertFalse(needed())
        settings.linkOn = true
        settings.needsRepair = true
        assertFalse(needed())
    }

    @Test
    fun withoutAConnectionTheSettingsSayTheState() {
        assertEquals(LinkStatus.NO_BADGE, idleStatus(settings))
        settings.badge = "badge address"
        assertEquals(LinkStatus.WAITING, idleStatus(settings))
        settings.linkOn = false
        assertEquals(LinkStatus.OFF, idleStatus(settings))
        settings.needsRepair = true
        assertEquals(LinkStatus.REPAIR, idleStatus(settings))
    }

    @Test
    fun theWordAndTheColourOfEachState() {
        val expected = mapOf(
            LinkStatus.OFF to Pill("Arrêtée", Tone.NEUTRAL),
            LinkStatus.NO_BADGE to Pill("Aucun badge", Tone.NEUTRAL),
            LinkStatus.SEARCHING to Pill("Recherche…", Tone.NEUTRAL),
            LinkStatus.CONNECTING to Pill("Connexion…", Tone.NEUTRAL),
            LinkStatus.PAIRING to Pill("Association", Tone.NEUTRAL),
            LinkStatus.WAITING to Pill("En attente", Tone.NEUTRAL),
            LinkStatus.LINKED to Pill("Relié", Tone.SUCCESS),
            LinkStatus.REPAIR to Pill("À associer", Tone.DANGER),
            LinkStatus.BLUETOOTH_OFF to Pill("Bluetooth coupé", Tone.NEUTRAL),
            LinkStatus.UPDATE_BADGE to Pill("Mets à jour le badge", Tone.DANGER),
            LinkStatus.UPDATE_APP to Pill("Mets à jour RELAIS", Tone.DANGER),
        )
        assertEquals(expected, LinkStatus.entries.associateWith(::pill))
    }

    @Test
    fun theWordsOfThePermanentNotification() {
        assertEquals("En attente du badge", noticeText(LinkStatus.WAITING, account))
        assertEquals("Badge relié", noticeText(LinkStatus.LINKED, account))
        assertEquals("Badge relié, appel en cours", noticeText(LinkStatus.LINKED, account, calling = true))
        assertEquals("En attente du badge", noticeText(LinkStatus.WAITING, account, calling = true))
        assertEquals("Aucun compte relié", noticeText(LinkStatus.WAITING, Account.None))
        assertEquals("En attente du badge", noticeText(LinkStatus.WAITING, Account.Expired))
        assertEquals("Connexion au compte", noticeText(LinkStatus.NO_BADGE, Account.Waiting("u")))
        assertEquals("Liaison arrêtée", noticeText(LinkStatus.OFF, account))
        assertEquals("Tape le code à six chiffres affiché sur le badge.", noticeText(LinkStatus.PAIRING, account))
    }

    @Test
    fun theServiceRestartsAtBootAndAfterAnUpdate() {
        assertTrue(restarts("android.intent.action.BOOT_COMPLETED"))
        assertTrue(restarts("android.intent.action.MY_PACKAGE_REPLACED"))
        assertFalse(restarts("android.intent.action.PACKAGE_REPLACED"))
        assertFalse(restarts(null))
    }

    @Test
    fun theNotificationSaysThatATrialIsUnderWay() {
        for (status in listOf(LinkStatus.NO_BADGE, LinkStatus.WAITING, LinkStatus.OFF, LinkStatus.REPAIR)) {
            assertEquals("Essai d'appel en cours", noticeText(status, account, trying = true))
        }
    }

    @Test
    fun aMismatchKeepsTheServiceButIsShownInPlaceOfWaiting() {
        settings.badge = "badge address"
        settings.badgeVersion = 0
        assertEquals(LinkStatus.UPDATE_BADGE, idleStatus(settings))
        assertTrue(needed())
        settings.linkOn = false
        assertEquals(LinkStatus.OFF, idleStatus(settings))
    }

    @Test
    fun withoutThePermissionASavedBadgeIsNotAwaited() {
        assertEquals(LinkStatus.NO_BADGE, shownStatus(settings, allowed = false))
        settings.badge = "badge address"
        assertEquals(LinkStatus.OFF, shownStatus(settings, allowed = false))
        assertEquals(LinkStatus.WAITING, shownStatus(settings, allowed = true))
    }

    @Test
    fun theLinkTestIsRefusedWithTheRealReason() {
        fun refusal(allowed: Boolean = true, bluetooth: Boolean = true) = testRefusal(settings, allowed, bluetooth)
        assertEquals("Aucun badge associé.", refusal())
        settings.badge = "badge address"
        assertEquals(null, refusal())
        assertEquals("Autorise les appareils à proximité.", refusal(allowed = false))
        assertEquals("Active le Bluetooth.", refusal(bluetooth = false))
        settings.badgeVersion = 0
        assertEquals("Mets à jour le badge.", refusal())
        settings.badgeVersion = 2
        assertEquals("Mets à jour RELAIS.", refusal())
        settings.linkOn = false
        assertEquals("Liaison arrêtée.", refusal())
        settings.needsRepair = true
        assertEquals(REPAIR_TEXT, refusal())
    }

    @Test
    fun theSignInNoticeRingsOnlyWhenTheAccountExpires() {
        val waiting = Account.Waiting("u")
        assertTrue(signInRings(account, Account.Expired))
        // A restart of the app, then a cancelled sign-in: it was said already.
        assertFalse(signInRings(null, Account.Expired))
        assertFalse(signInRings(Account.Expired, Account.Expired))
        assertFalse(signInRings(account, waiting))
        assertFalse(signInRings(Account.None, Account.Expired))
    }

    @Test
    fun anApprovalIsKnownByItsChat() {
        assertEquals("chat1", chatOf("https://webui.example.test/c/chat1"))
    }

    @Test
    fun anAlertSaysWhatItWaitsFor() {
        assertEquals("À valider dans Open WebUI" to null, wording(null))
        assertEquals("Trip" to "Autorisation demandée : mail", wording(Told(AlertKind.Permission, "Trip", "mail")))
        assertEquals("Trip" to "Question : How?", wording(Told(AlertKind.Question, "Trip", "How?")))
        assertEquals("Trip" to "Done", wording(Told(AlertKind.Message, "Trip", "Done")))
        assertEquals("Trip" to "Réponse terminée", wording(Told(AlertKind.Message, "Trip", "")))
    }
}
