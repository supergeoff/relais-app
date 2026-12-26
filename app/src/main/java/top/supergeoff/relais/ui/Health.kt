package top.supergeoff.relais.ui

/** The settings of the phone that the app can read. */
data class Health(val bluetooth: Boolean, val notifications: Boolean, val battery: Boolean)

/** The first setting to correct, or null when the three are right. */
fun healthNotice(health: Health): NoticeText? {
    fun wrong(text: String, fix: Fix) = NoticeText(text, Tone.WARNING, fix)
    return when {
        !health.bluetooth -> wrong("Autorise les appareils à proximité.", Fix.BLUETOOTH)
        !health.notifications -> wrong("Autorise les notifications.", Fix.NOTIFICATIONS)
        !health.battery -> wrong("L'économiseur de batterie peut couper la liaison avec le badge.", Fix.BATTERY)
        else -> null
    }
}

/** The line of the help page on the home page. */
fun healthSummary(health: Health) =
    if (healthNotice(health) == null) "Réglages du téléphone" else "Un réglage est à corriger"
