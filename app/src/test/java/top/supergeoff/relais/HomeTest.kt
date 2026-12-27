package top.supergeoff.relais

import java.time.ZoneId
import java.time.ZonedDateTime
import top.supergeoff.relais.Answer
import top.supergeoff.relais.ui.voiceNotice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import top.supergeoff.relais.ui.DeviceChoice
import top.supergeoff.relais.ui.Fix
import top.supergeoff.relais.ui.Health
import top.supergeoff.relais.ui.NoticeText
import top.supergeoff.relais.ui.Page
import top.supergeoff.relais.ui.Step
import top.supergeoff.relais.ui.Tone
import top.supergeoff.relais.ui.badgeDetail
import top.supergeoff.relais.ui.badgeNotice
import top.supergeoff.relais.ui.connecting
import top.supergeoff.relais.ui.deviceChoices
import top.supergeoff.relais.ui.home
import top.supergeoff.relais.ui.homeLines
import top.supergeoff.relais.ui.lastErrorText
import top.supergeoff.relais.ui.newMessages
import top.supergeoff.relais.ui.problemNotice
import top.supergeoff.relais.ui.refusedForGood
import top.supergeoff.relais.ui.signInMessage
import top.supergeoff.relais.ui.silentBefore
import top.supergeoff.relais.ui.spokenState
import top.supergeoff.relais.ui.stacked
import top.supergeoff.relais.ui.trialPermissions
import top.supergeoff.relais.ui.versionDetail

/** One test per situation of the mockup's home page. */
class HomeTest {
    private val settings = Settings(MemoryPreferences())
    private val account = Account.In("Camille", "https://chat.exemple.fr")
    private val good = Health(bluetooth = true, notifications = true, battery = true)

    private fun at(day: Int, hour: Int, minute: Int) =
        ZonedDateTime.of(2026, 12, day, hour, minute, 0, 0, ZoneId.systemDefault()).toInstant().toEpochMilli()

    private val now = at(26, 10, 0)

    private fun home(
        account: Account = this.account,
        status: LinkStatus = LinkStatus.WAITING,
        version: String? = "0.14.2",
        health: Health = good,
    ) = home(account, status, settings, version, health, now)

    private fun associated() {
        settings.badge = "badge address"
        settings.battery = 82
        settings.lastWake = at(26, 9, 12)
        settings.server = "https://chat.exemple.fr"
    }

    @Test
    fun firstLaunch() {
        val home = home(Account.None, LinkStatus.NO_BADGE, null, Health(false, false, false))
        assertEquals("Aucun badge", home.pill)
        assertEquals(Step.SIGN_IN, home.step)
        assertNull(home.notice)
    }

    @Test
    fun signingInThroughTheBrowser() {
        val home = home(Account.Waiting("https://chat.exemple.fr/auth"), LinkStatus.NO_BADGE, null)
        assertEquals("Aucun badge", home.pill)
        assertEquals(Step.WAIT_BROWSER, home.step)
        assertNull(home.notice)
    }

    @Test
    fun accountLinkedBadgeToAssociate() {
        val home = home(status = LinkStatus.NO_BADGE)
        assertEquals("Aucun badge", home.pill)
        assertEquals(Step.PAIR, home.step)
        assertEquals("Camille, chat.exemple.fr", home.account)
        assertNull(home.notice)
    }

    @Test
    fun associationCode() {
        val home = home(status = LinkStatus.PAIRING)
        assertEquals("Association", home.pill)
        assertEquals(Step.PAIR, home.step)
        assertEquals(NoticeText("Tape le code à six chiffres affiché sur le badge.", Tone.NEUTRAL), home.notice)
    }

    @Test
    fun everythingIsReady() {
        associated()
        val home = home()
        assertEquals("En attente", home.pill)
        assertEquals(Tone.NEUTRAL, home.tone)
        assertEquals(Step.READY, home.step)
        assertNull(home.notice)
        assertEquals("Dernier réveil à 09:12, batterie à 82 %", home.badge)
        assertEquals("Camille, chat.exemple.fr", home.account)
        assertEquals("Celui de mon compte, réponse écrite", home.conversation)
    }

    @Test
    fun conversationUnderWay() {
        associated()
        val home = home(status = LinkStatus.LINKED)
        assertEquals("Relié", home.pill)
        assertEquals(Tone.SUCCESS, home.tone)
        assertEquals("Relié, batterie à 82 %", home.badge)
    }

    @Test
    fun aPhoneSettingToCorrect() {
        associated()
        val home = home(health = good.copy(battery = false))
        assertEquals(
            NoticeText("L'économiseur de batterie peut couper la liaison avec le badge.", Tone.WARNING, Fix.BATTERY),
            home.notice,
        )
    }

    @Test
    fun anApprovalIsAskedLikeAConversation() {
        associated()
        val home = home(status = LinkStatus.LINKED)
        assertEquals("Relié", home.pill)
        assertNull(home.notice)
    }

    @Test
    fun signedOut() {
        associated()
        val home = home(Account.None, version = null)
        assertEquals("En attente", home.pill)
        assertEquals(Step.SIGN_IN, home.step)
        assertNull(home.notice)
        assertEquals("Dernier réveil à 09:12, batterie à 82 %", home.badge)
    }

    @Test
    fun theSessionExpired() {
        associated()
        val home = home(Account.Expired, version = null)
        assertEquals("En attente", home.pill)
        assertEquals(Step.SIGN_IN, home.step)
        assertEquals(
            NoticeText("Ta session a expiré. Reconnecte-toi pour reparler au badge.", Tone.DANGER),
            home.notice,
        )
    }

    @Test
    fun aNewerServer() {
        associated()
        assertEquals("Plus récente que RELAIS", versionDetail("0.15.0", settings))
        assertEquals("Vérifiée avec RELAIS", versionDetail("0.14.2", settings))
        assertNull(versionDetail("0.14.1", settings))
        assertNull(versionDetail(null, settings))
        val home = home(version = "0.15.0")
        assertEquals(
            NoticeText(
                "Ton serveur est en version 0.15.0. RELAIS a été vérifiée avec la 0.14.2. " +
                    "Ce message disparaîtra après un appel réussi.",
                Tone.WARNING,
                Fix.TRY_CALL,
            ),
            home.notice,
        )
    }

    @Test
    fun aNewerServerThatAnsweredACallIsNotTold() {
        associated()
        settings.calledVersion = "0.15.0"
        assertNull(home(version = "0.15.0").notice)
        assertEquals("Vérifiée avec RELAIS", versionDetail("0.15.0", settings))
        // The next version is told again.
        assertEquals("Plus récente que RELAIS", versionDetail("0.15.1", settings))
        assertEquals(Fix.TRY_CALL, home(version = "0.15.1").notice!!.fix)
    }

    @Test
    fun theBadgeIsToAssociateAgain() {
        associated()
        settings.needsRepair = true
        val home = home(status = LinkStatus.REPAIR)
        assertEquals("À associer", home.pill)
        assertEquals(Tone.DANGER, home.tone)
        assertEquals(Step.PAIR, home.step)
        assertEquals(
            NoticeText("Le badge ne reconnaît plus ce téléphone. Associe-le de nouveau.", Tone.DANGER, Fix.ASSOCIATE),
            home.notice,
        )
    }

    @Test
    fun oneMessageInTheOrderOfPriority() {
        associated()
        settings.needsRepair = true
        val bad = Health(false, false, false)
        fun text(account: Account = this.account, status: LinkStatus = LinkStatus.REPAIR, health: Health = bad) =
            home(account, status, "0.15.0", health).notice!!.text
        assertEquals("Ta session a expiré. Reconnecte-toi pour reparler au badge.", text(Account.Expired))
        assertEquals("Le badge ne reconnaît plus ce téléphone. Associe-le de nouveau.", text())
        settings.needsRepair = false
        assertEquals("Mets à jour le badge.", text(status = LinkStatus.UPDATE_BADGE))
        assertEquals("Mets à jour RELAIS.", text(status = LinkStatus.UPDATE_APP))
        assertEquals("Autorise les appareils à proximité.", text(status = LinkStatus.WAITING))
        assertEquals(Fix.TRY_CALL, home(version = "0.15.0").notice!!.fix)
    }

    @Test
    fun theLinesOfTheHomePage() {
        associated()
        settings.linkOn = false
        assertEquals("Liaison arrêtée", home(status = LinkStatus.OFF).badge)
        settings.linkOn = true
        settings.battery = null
        settings.lastWake = at(24, 18, 5)
        assertEquals("Dernier réveil le 24/12 à 18:05", home().badge)
        settings.lastWake = null
        assertEquals("Pas encore réveillé", home().badge)
        settings.model = "Modèle rapide"
        assertEquals("Modèle rapide, réponse écrite", home().conversation)
        settings.answer = Answer.BADGE
        assertEquals("Modèle rapide, réponse sur le badge", home().conversation)
        settings.answer = Answer.PHONE
        assertEquals("Modèle rapide, réponse sur le téléphone", home().conversation)
        settings.device = Chosen("address", "Écouteurs")
        assertEquals("Modèle rapide, réponse sur Écouteurs", home().conversation)
        assertEquals("chat.exemple.fr", home(Account.In("", "https://chat.exemple.fr/")).account)
    }

    @Test
    fun theBadgePageSaysSinceWhenOrThatTheLinkIsOff() {
        associated()
        assertEquals("Dernier réveil à 09:12", badgeDetail(settings, LinkStatus.WAITING, now))
        assertEquals("Relié depuis 09:12", badgeDetail(settings, LinkStatus.LINKED, now))
        settings.linkOn = false
        assertEquals("Le badge ne peut pas joindre le téléphone", badgeDetail(settings, LinkStatus.OFF, now))
    }

    @Test
    fun theLastError() {
        assertEquals("Aucune", lastErrorText(null, now))
        assertEquals("Pas de réseau, aujourd'hui à 08:12", lastErrorText(at(26, 8, 12) to "Pas de réseau", now))
        assertEquals("Pas de réseau, le 24/12 à 08:12", lastErrorText(at(24, 8, 12) to "Pas de réseau", now))
    }

    @Test
    fun aProblemOfTheBadgeIsSaidWhenNothingMoreUrgentIs() {
        val newer = NoticeText("new", Tone.WARNING, Fix.TRY_CALL)
        val urgent = NoticeText("expired", Tone.DANGER)
        assertEquals(NoticeText("Badge introuvable.", Tone.DANGER), problemNotice(null, "Badge introuvable."))
        assertEquals("Badge introuvable.", problemNotice(newer, "Badge introuvable.")!!.text)
        assertEquals(urgent, problemNotice(urgent, "Badge introuvable."))
        assertNull(problemNotice(null, null))
    }

    @Test
    fun aRefusalThatAndroidNoLongerAsksAboutLeadsToTheSettings() {
        val asked = listOf("scan", "connect", "notify")
        fun forGood(granted: List<Boolean>, askedEarlier: Boolean, asksBefore: Boolean, asksAfter: Boolean) =
            refusedForGood(
                asked, granted, setOf("scan", "connect"),
                silentBefore(asked, { askedEarlier }, { asksBefore }),
            ) { asksAfter }
        val refused = listOf(false, false, false)
        assertTrue(forGood(refused, askedEarlier = true, asksBefore = false, asksAfter = false))
        // A first dialog dismissed without an answer.
        assertFalse(forGood(refused, askedEarlier = false, asksBefore = false, asksAfter = false))
        // Refused just now: Android was still asking before.
        assertFalse(forGood(refused, askedEarlier = true, asksBefore = true, asksAfter = false))
        assertFalse(forGood(refused, askedEarlier = true, asksBefore = false, asksAfter = true))
        // A refusal of the notifications alone does not count.
        assertFalse(forGood(listOf(true, true, false), askedEarlier = true, asksBefore = false, asksAfter = false))
    }

    @Test
    fun theLinesOfTheHomePageAtEachStep() {
        assertEquals(
            listOf(Page.BADGE, Page.ACCOUNT, Page.CONVERSATION, Page.DIAGNOSTIC, Page.HELP),
            homeLines(Step.READY, hasBadge = true),
        )
        assertEquals(listOf(Page.CONVERSATION, Page.DIAGNOSTIC, Page.HELP), homeLines(Step.PAIR, hasBadge = false))
        assertEquals(listOf(Page.CONVERSATION, Page.DIAGNOSTIC, Page.HELP), homeLines(Step.PAIR, hasBadge = true))
        assertEquals(listOf(Page.BADGE, Page.HELP), homeLines(Step.SIGN_IN, hasBadge = true))
        assertEquals(emptyList<Page>(), homeLines(Step.WAIT_BROWSER, hasBadge = false))
    }

    @Test
    fun theOpenMicrophoneIsNotAnnounced() {
        assertNull(spokenState(TrialState.Talking(0)))
        assertNull(spokenState(TrialState.Idle))
        assertEquals("Réponse en cours…", spokenState(TrialState.Thinking))
        assertEquals("À valider dans Open WebUI", spokenState(TrialState.Waiting))
        assertEquals("Réussi", spokenState(TrialState.Done("a", 0, "b", 0)))
        assertEquals("Le micro s'est arrêté.", spokenState(TrialState.Failed("Le micro s'est arrêté.")))
    }

    @Test
    fun theSignInMessageIsNotAProblemOfTheBadge() {
        assertEquals("Aucun navigateur sur ce téléphone.", signInMessage(Account.Waiting("u"), null, noBrowser = true))
        assertEquals("refused", signInMessage(Account.None, "refused", noBrowser = false))
        assertNull(signInMessage(account, "refused", noBrowser = true))
    }

    @Test
    fun aChosenDeviceThatIsAbsentStaysInTheList() {
        val outputs = listOf(Output(2, Kind.EARPHONES, "AA", "Buds", bluetooth = true), Output(3, Kind.EARPHONES, "", "Wire"))
        assertEquals(
            listOf(
                DeviceChoice(Chosen("AA", "Buds"), "Connectés en Bluetooth", true),
                DeviceChoice(Chosen("", "Wire"), "Branchés au téléphone", false),
            ),
            deviceChoices(Chosen("AA", "Buds"), outputs),
        )
        assertEquals(DeviceChoice(Chosen("BB", "Car"), "Non connecté", true), deviceChoices(Chosen("BB", "Car"), outputs).last())
        assertEquals(listOf(false, true), deviceChoices(Chosen("CC", "Wire"), outputs).map { it.selected })
        assertEquals(2, deviceChoices(null, outputs).size)
    }

    @Test
    fun theMessageOfTheBadgePage() {
        associated()
        assertNull(badgeNotice(LinkStatus.WAITING, settings))
        assertEquals("Tape le code à six chiffres affiché sur le badge.", badgeNotice(LinkStatus.PAIRING, settings)!!.text)
        settings.needsRepair = true
        assertEquals(Fix.ASSOCIATE, badgeNotice(LinkStatus.REPAIR, settings)!!.fix)
        assertNull(badgeNotice(LinkStatus.SEARCHING, settings))
    }

    @Test
    fun aMessageIsAnnouncedWhenItsTextIsNew() {
        assertEquals(listOf("b"), newMessages(listOf("a"), listOf("a", "b")))
        assertEquals(emptyList<String>(), newMessages(listOf("a", "b"), listOf("b")))
    }

    @Test
    fun aButtonGoesUnderItsTextWhenTheTextIsLarge() {
        assertFalse(stacked(1f))
        assertTrue(stacked(1.3f))
    }

    @Test
    fun aSignInShowsThatItWorksUntilTheBrowserOrAnError() {
        assertTrue(connecting(wanted = true, Account.None, null))
        assertTrue(connecting(wanted = true, Account.Expired, null))
        assertFalse(connecting(wanted = false, Account.None, null))
        assertFalse(connecting(wanted = true, Account.Waiting("u"), null))
        assertFalse(connecting(wanted = true, account, null))
        assertFalse(connecting(wanted = true, Account.None, "refused"))
    }

    @Test
    fun theFirstTrialAlsoAsksForTheNotifications() {
        val microphone = "android.permission.RECORD_AUDIO"
        val notifications = "android.permission.POST_NOTIFICATIONS"
        fun asked(mic: Boolean, notified: Boolean, before: Boolean, sdk: Int = 34) =
            trialPermissions(mic, notified, before, sdk)
        assertEquals(listOf(microphone, notifications), asked(mic = false, notified = false, before = false))
        assertEquals(listOf(notifications), asked(mic = true, notified = false, before = false))
        // Refused once, the notifications are not asked again, and never stop the trial.
        assertEquals(emptyList<String>(), asked(mic = true, notified = false, before = true))
        assertEquals(listOf(microphone), asked(mic = false, notified = false, before = true))
        assertEquals(listOf(microphone), asked(mic = false, notified = false, before = false, sdk = 32))
    }

    @Test
    fun theLastErrorHasOneFullStopAtMost() {
        assertEquals(
            "Le micro ne s'ouvre pas, aujourd'hui à 08:12",
            lastErrorText(at(26, 8, 12) to "Le micro ne s'ouvre pas.", now),
        )
    }

    @Test
    fun aBadgeThatCannotSpeakIsToBeAssociatedAgain() {
        val text = "Mets le badge à jour, puis oublie-le et associe-le de nouveau pour entendre la réponse."
        assertEquals(text, voiceNotice(Answer.BADGE, hasBadge = true, withoutVoice = true)?.text)
        assertNull(voiceNotice(Answer.BADGE, hasBadge = true, withoutVoice = false))
        assertNull(voiceNotice(Answer.BADGE, hasBadge = false, withoutVoice = true))
        assertNull(voiceNotice(Answer.PHONE, hasBadge = true, withoutVoice = true))
    }
}
