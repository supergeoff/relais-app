package top.supergeoff.badgeessai

enum class Tone { NEUTRAL, SUCCESS, WARNING, DANGER }

/** How the header says the link status: a short pill, and a [notice] when the full text matters. */
data class LinkState(val label: String, val tone: Tone = Tone.NEUTRAL, val notice: String? = null, val noticeTone: Tone = Tone.NEUTRAL)

fun linkState(status: String, associated: Boolean, repair: Boolean): LinkState {
    val idle = when {
        repair -> LinkState("À associer", Tone.DANGER)
        !associated -> LinkState("Aucun badge")
        else -> LinkState("En attente")
    }
    return when (status) {
        "Badge relié" -> LinkState("Relié", Tone.SUCCESS)
        "En attente du badge", "À associer de nouveau" -> idle
        "Liaison arrêtée" -> if (associated && !repair) LinkState("Arrêtée") else idle
        "Recherche du badge…" -> LinkState("Recherche…")
        "Connexion au badge…" -> LinkState("Connexion…")
        "Bluetooth coupé" -> LinkState(status)
        "Tape le code à six chiffres lu sur l'ordinateur" -> LinkState("Association", notice = "$status.")
        else -> idle.copy(notice = "$status.", noticeTone = Tone.DANGER)
    }
}
