package top.supergeoff.relais.ui

import java.net.URI
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import relay.SUPPORTED_VERSION
import relay.isNewer
import top.supergeoff.relais.Account
import top.supergeoff.relais.LinkStatus
import top.supergeoff.relais.Mode
import top.supergeoff.relais.PAIRING_TEXT
import top.supergeoff.relais.REPAIR_TEXT
import top.supergeoff.relais.Settings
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

/** One message at most, the most urgent one. */
private fun notice(
    account: Account, status: LinkStatus, settings: Settings, version: String?, health: Health,
): NoticeText? = when {
    account == Account.Expired ->
        NoticeText("Ta session a expiré. Reconnecte-toi pour reparler au badge.", Tone.DANGER)
    status == LinkStatus.PAIRING -> NoticeText(PAIRING_TEXT, Tone.NEUTRAL)
    settings.needsRepair && !associating(status, settings) -> NoticeText(REPAIR_TEXT, Tone.DANGER, Fix.ASSOCIATE)
    status == LinkStatus.UPDATE_BADGE || status == LinkStatus.UPDATE_APP ->
        NoticeText("${pill(status).word}.", Tone.DANGER)
    // Without a badge, the phone has nothing to keep yet.
    settings.badge != null && healthNotice(health) != null -> healthNotice(health)
    account is Account.In && version != null && isNewer(version) -> NoticeText(
        "Ton serveur est en version $version. RELAIS a été vérifiée avec la $SUPPORTED_VERSION. " +
            "Lance l'essai d'appel pour contrôler.",
        Tone.WARNING,
        Fix.TRY_CALL,
    )
    else -> null
}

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
    val sound = if (settings.mode == Mode.DISCREET) "son discret" else "son sur ${settings.device?.name ?: "le téléphone"}"
    return "${settings.model ?: ACCOUNT_MODEL}, $sound"
}

fun lastErrorText(error: Pair<Long, String>?, now: Long): String {
    val (time, text) = error ?: return "Aucune"
    val day = if (sameDay(time, now)) "aujourd'hui " else ""
    return "$text, $day${moment(time, now)}"
}

/** A delay in seconds, with one decimal. */
fun seconds(ms: Long): String = String.format(Locale.FRANCE, "%.1f s", ms / 1000.0)
