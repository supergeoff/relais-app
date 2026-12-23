package relay

import java.time.Instant
import java.time.ZoneId
import java.time.temporal.ChronoUnit

/** The limits of the badge, those of the fictitious phone. */
internal const val TEXT_LIMIT = 1_200
internal const val TITLE_LIMIT = 40
internal const val LISTED = 10
internal const val SHOWN_MESSAGES = 6
internal const val NEW_CONVERSATION = "Nouvelle conversation"

private val HEADING = Regex("^\\s{0,3}#{1,6}\\s+")
private val LINK = Regex("!?\\[([^\\]]*)]\\([^)]*\\)")
private val BOLD = Regex("(\\*\\*|__)(?=\\S)(.+?)(?<=\\S)\\1")
private val CODE = Regex("`([^`]*)`")

/** Without the Markdown that a small screen shows badly. The content of code blocks is left as it is. */
internal fun plain(markdown: String): String {
    var fenced = false
    val lines = markdown.lines().mapNotNull { line ->
        if (line.trimStart().startsWith("```")) {
            fenced = !fenced
            null
        } else if (fenced) {
            line
        } else {
            line.replace(HEADING, "").replace(LINK, "$1").replace(BOLD, "$2").replace(CODE, "$1")
        }
    }
    return lines.joinToString("\n").trim()
}

/** At most [max] characters, cut between two words, and whether something was cut. */
internal fun shorten(text: String, max: Int): Pair<String, Boolean> {
    if (text.codePointCount(0, text.length) <= max) return text to false
    val end = text.offsetByCodePoints(0, max)
    // The character after the limit tells whether the last word is whole.
    val space = (end downTo 1).firstOrNull { text[it].isWhitespace() } ?: end
    return text.substring(0, space).trimEnd() to true
}

/** When a conversation was last used, as the badge writes it, at the local time. */
internal fun whenLabel(updated: Instant, now: Instant, zone: ZoneId): String {
    val days = ChronoUnit.DAYS.between(updated.atZone(zone).toLocalDate(), now.atZone(zone).toLocalDate())
    return when {
        days <= 0 -> "Aujourd'hui"
        days == 1L -> "Hier"
        days < 7 -> "Il y a $days jours"
        days < 14 -> "La semaine dernière"
        else -> "Il y a ${days / 7} semaines"
    }
}
