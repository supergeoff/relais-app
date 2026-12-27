package top.supergeoff.relais.ui

import android.Manifest
import java.net.URI
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import relay.SUPPORTED_VERSION
import relay.isNewer
import top.supergeoff.relais.Account
import top.supergeoff.relais.Chosen
import top.supergeoff.relais.LinkStatus
import top.supergeoff.relais.Answer
import top.supergeoff.relais.Output
import top.supergeoff.relais.PAIRING_TEXT
import top.supergeoff.relais.REPAIR_TEXT
import top.supergeoff.relais.Settings
import top.supergeoff.relais.TrialState
import top.supergeoff.relais.pill

/** What a colour says, always with a word beside it. */
enum class Tone { NEUTRAL, SUCCESS, WARNING, DANGER }

enum class Page(val title: String) {
    HOME("RELAIS"), BADGE("Badge"), ACCOUNT("Compte"), CONVERSATION("Conversation"), DIAGNOSTIC("Diagnostic"),
    HELP("Aide"),
}

/** What the button of a message does. */
enum class Fix { ASSOCIATE, TRY_CALL, BLUETOOTH, NOTIFICATIONS, BATTERY }

fun fixLabel(fix: Fix) = when (fix) {
    Fix.ASSOCIATE -> "Associer"
    Fix.TRY_CALL -> "Essayer un appel"
    else -> "Corriger"
}

data class NoticeText(val text: String, val tone: Tone, val fix: Fix? = null)

enum class Step { SIGN_IN, WAIT_BROWSER, PAIR, READY }

/** What the home page shows. */
data class Home(
    val pill: String,
    val tone: Tone,
    val notice: NoticeText?,
    val step: Step,
    val badge: String,
    val account: String,
    val conversation: String,
)

/** An association is under way. */
fun associating(status: LinkStatus, settings: Settings) = status == LinkStatus.SEARCHING ||
    status == LinkStatus.PAIRING ||
    (status == LinkStatus.CONNECTING && (settings.badge == null || settings.needsRepair))

fun home(
    account: Account, status: LinkStatus, settings: Settings, version: String?, health: Health, now: Long,
): Home {
    val pill = pill(status)
    val step = when {
        account is Account.Waiting -> Step.WAIT_BROWSER
        account !is Account.In -> Step.SIGN_IN
        settings.badge == null || settings.needsRepair || associating(status, settings) -> Step.PAIR
        else -> Step.READY
    }
    return Home(
        pill.word,
        pill.tone,
        notice(account, status, settings, version, health),
        step,
        badgeLine(settings, status, now),
        accountLine(account),
        conversationLine(settings),
    )
}

/** Newer than what RELAIS was tried with, and no call was answered on it yet. */
private fun isUntried(version: String?, settings: Settings) =
    version != null && isNewer(version) && version != settings.calledVersion

/** On the page of the account, under the version of the server. */
fun versionDetail(version: String?, settings: Settings) = when {
    isUntried(version, settings) -> "Plus récente que RELAIS"
    version != null && (version == SUPPORTED_VERSION || version == settings.calledVersion) -> "Vérifiée avec RELAIS"
    else -> null
}

/** One message at most, the most urgent one. */
private fun notice(
    account: Account, status: LinkStatus, settings: Settings, version: String?, health: Health,
): NoticeText? = when {
    account == Account.Expired ->
        NoticeText("Ta session a expiré. Reconnecte-toi pour reparler au badge.", Tone.DANGER)
    badgeNotice(status, settings) != null -> badgeNotice(status, settings)
    status == LinkStatus.UPDATE_BADGE || status == LinkStatus.UPDATE_APP ->
        NoticeText("${pill(status).word}.", Tone.DANGER)
    // Without a badge, the phone has nothing to keep yet.
    settings.badge != null && healthNotice(health) != null -> healthNotice(health)
    account is Account.In && isUntried(version, settings) -> NoticeText(
        "Ton serveur est en version $version. RELAIS a été vérifiée avec la $SUPPORTED_VERSION. " +
            "Ce message disparaîtra après un appel réussi.",
        Tone.WARNING,
        Fix.TRY_CALL,
    )
    else -> null
}

/** On the page of the conversation: the badge was chosen to say the answer and cannot yet. */
fun voiceNotice(answer: Answer, hasBadge: Boolean, withoutVoice: Boolean): NoticeText? =
    NoticeText("Mets le badge à jour, puis oublie-le et associe-le de nouveau pour entendre la réponse.", Tone.NEUTRAL)
        .takeIf { answer == Answer.BADGE && hasBadge && withoutVoice }

/** What is said of the badge itself, on the home page and on its own. */
fun badgeNotice(status: LinkStatus, settings: Settings): NoticeText? = when {
    status == LinkStatus.PAIRING -> NoticeText(PAIRING_TEXT, Tone.NEUTRAL)
    settings.needsRepair && !associating(status, settings) -> NoticeText(REPAIR_TEXT, Tone.DANGER, Fix.ASSOCIATE)
    else -> null
}

/**
 * The permissions that Android was asked for earlier and no longer asks about, to be read before asking.
 * [asksAgain] is Android's `shouldShowRequestPermissionRationale`, also false before a first request.
 */
fun silentBefore(asked: List<String>, askedEarlier: (String) -> Boolean, asksAgain: (String) -> Boolean) =
    asked.filter { askedEarlier(it) && !asksAgain(it) }.toSet()

/**
 * Whether a permission of [among] was refused without Android asking: only the settings of the app can
 * then allow it.
 */
fun refusedForGood(
    asked: List<String>, granted: List<Boolean>, among: Set<String>, silentBefore: Set<String>,
    asksAgain: (String) -> Boolean,
) = asked.indices.any {
    !granted[it] && asked[it] in among && asked[it] in silentBefore && !asksAgain(asked[it])
}

/** Between the tap on « Se connecter » and the browser, or what went wrong. */
fun connecting(wanted: Boolean, account: Account, error: String?) =
    wanted && (account == Account.None || account == Account.Expired) && error == null

/**
 * What to ask for before a trial of a call. The notifications, which a phone without a badge was never
 * asked for, are only asked once: the trial does without them.
 */
fun trialPermissions(microphone: Boolean, notifications: Boolean, notificationsAsked: Boolean, sdk: Int) =
    listOfNotNull(
        Manifest.permission.RECORD_AUDIO.takeUnless { microphone },
        Manifest.permission.POST_NOTIFICATIONS.takeIf { sdk >= 33 && !notifications && !notificationsAsked },
    )

/** The lines of the home page that open another one. */
fun homeLines(step: Step, hasBadge: Boolean): List<Page> = when (step) {
    Step.READY -> listOf(Page.BADGE, Page.ACCOUNT, Page.CONVERSATION, Page.DIAGNOSTIC, Page.HELP)
    Step.PAIR -> listOf(Page.CONVERSATION, Page.DIAGNOSTIC, Page.HELP)
    Step.SIGN_IN, Step.WAIT_BROWSER -> if (hasBadge) listOf(Page.BADGE, Page.HELP) else emptyList()
}

/** What is announced of the trial. Nothing while the microphone is open: it would hear it. */
fun spokenState(trial: TrialState) = when (trial) {
    TrialState.Idle, is TrialState.Talking -> null
    TrialState.Thinking -> "Réponse en cours…"
    TrialState.Waiting -> "À valider dans Open WebUI"
    is TrialState.Done -> "Réussi"
    is TrialState.Failed -> trial.text
}

/** What the sign-in has to say, once it has not succeeded. */
fun signInMessage(account: Account, error: String?, noBrowser: Boolean) = when {
    account is Account.In -> null
    noBrowser -> "Aucun navigateur sur ce téléphone."
    else -> error
}

data class DeviceChoice(val device: Chosen, val detail: String, val selected: Boolean)

/** The devices of the list, the phone apart. The chosen one stays there while it is away. */
fun deviceChoices(chosen: Chosen?, outputs: List<Output>): List<DeviceChoice> {
    // As the route finds it: by its address, else by its name when Android hides an address.
    val there = chosen?.let {
        outputs.firstOrNull { it.address.isNotEmpty() && it.address == chosen.address }
            ?: outputs.firstOrNull { (it.address.isEmpty() || chosen.address.isEmpty()) && it.name == chosen.name }
    }
    val listed = outputs.map {
        val detail = if (it.bluetooth) "Connectés en Bluetooth" else "Branchés au téléphone"
        DeviceChoice(Chosen(it.address, it.name), detail, it === there)
    }
    return if (chosen == null || there != null) listed else listed + DeviceChoice(chosen, "Non connecté", true)
}

/** The messages that were not there before, which alone are announced. */
fun newMessages(before: List<String>, now: List<String>) = now.filter { it !in before }

/** Whether a button at the end of a line goes under its text. */
fun stacked(fontScale: Float) = fontScale > 1.15f

/** Why the last thing asked of the badge failed, unless something more urgent is said. */
fun problemNotice(notice: NoticeText?, problem: String?) =
    if (problem != null && (notice == null || notice.fix == Fix.TRY_CALL)) NoticeText(problem, Tone.DANGER)
    else notice

private fun formatted(time: Long, pattern: String) =
    DateTimeFormatter.ofPattern(pattern, Locale.FRANCE).format(Instant.ofEpochMilli(time).atZone(ZoneId.systemDefault()))

private fun sameDay(time: Long, now: Long) = formatted(time, "yyyyMMdd") == formatted(now, "yyyyMMdd")

/** "à 09:12", or with the day when it is not today. */
private fun moment(time: Long, now: Long) =
    formatted(time, if (sameDay(time, now)) "'à' HH:mm" else "'le' dd/MM 'à' HH:mm")

private fun lastWake(settings: Settings, now: Long) =
    settings.lastWake?.let { "Dernier réveil ${moment(it, now)}" } ?: "Pas encore réveillé"

private fun badgeLine(settings: Settings, status: LinkStatus, now: Long): String {
    if (settings.badge == null) return ""
    if (!settings.linkOn) return "Liaison arrêtée"
    val state = if (status == LinkStatus.LINKED) "Relié" else lastWake(settings, now)
    return state + settings.battery?.let { ", batterie à $it %" }.orEmpty()
}

/** Under the switch of the link. */
fun badgeDetail(settings: Settings, status: LinkStatus, now: Long): String {
    if (!settings.linkOn) return "Le badge ne peut pas joindre le téléphone"
    val since = settings.lastWake
    return if (status == LinkStatus.LINKED && since != null) "Relié depuis ${formatted(since, "HH:mm")}"
    else lastWake(settings, now)
}

/** The address of the server without what every address has. */
fun host(server: String) = runCatching { URI(server).authority }.getOrNull() ?: server

private fun accountLine(account: Account) = if (account is Account.In) {
    listOf(account.name, host(account.server)).filter { it.isNotEmpty() }.joinToString(", ")
} else {
    ""
}

const val ACCOUNT_MODEL = "Celui de mon compte"

private fun conversationLine(settings: Settings): String {
    val answer = when (settings.answer) {
        Answer.SILENT -> "réponse écrite"
        Answer.BADGE -> "réponse sur le badge"
        Answer.PHONE -> "réponse sur ${settings.device?.name ?: "le téléphone"}"
    }
    return "${settings.model ?: ACCOUNT_MODEL}, $answer"
}

fun lastErrorText(error: Pair<Long, String>?, now: Long): String {
    val (time, said) = error ?: return "Aucune"
    val text = said.removeSuffix(".")
    val day = if (sameDay(time, now)) "aujourd'hui " else ""
    return "$text, $day${moment(time, now)}"
}

/** A delay in seconds, with one decimal. */
fun seconds(ms: Long): String = String.format(Locale.FRANCE, "%.1f s", ms / 1000.0)
