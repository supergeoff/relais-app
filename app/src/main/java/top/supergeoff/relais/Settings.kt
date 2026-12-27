package top.supergeoff.relais

import android.content.SharedPreferences

/** Where the answer is read aloud. [BADGE] behaves as [SILENT] while the badge cannot be spoken to. */
enum class Answer { SILENT, BADGE, PHONE }

/** Where the chimes are heard: microphone open, take sent, take cancelled. */
enum class Beep { NONE, BADGE, PHONE }

/** The audio device picked for what the phone plays: answers and chimes. Without one, it is the phone. */
data class Chosen(val address: String, val name: String)

/** What the app keeps besides the session. A value it does not understand reads as the default. */
class Settings(private val prefs: SharedPreferences) {
    var model: String?
        get() = prefs.getString("model", null)
        set(v) = put("model", v)

    /** Until it is chosen, the "mode" of the earlier versions tells: only the loud one was on the phone. */
    var answer: Answer
        get() {
            val stored = prefs.getString("answer", null)
                ?: return if (prefs.getString("mode", null) == "LOUD") Answer.PHONE else Answer.SILENT
            return Answer.entries.firstOrNull { it.name == stored } ?: Answer.SILENT
        }
        set(v) = put("answer", v.name)

    var device: Chosen?
        get() {
            val address = shownAddress(prefs.getString("deviceAddress", null) ?: return null)
            return Chosen(address, prefs.getString("deviceName", null) ?: return null)
        }
        set(v) = prefs.edit().putString("deviceAddress", v?.address).putString("deviceName", v?.name).apply()

    var idleSeconds: Int
        get() = prefs.getInt("idleSeconds", DEFAULT_IDLE).takeIf { it in IDLE_CHOICES } ?: DEFAULT_IDLE
        set(v) = prefs.edit().putInt("idleSeconds", v).apply()

    /** Until it is chosen, the switch "beep" of the earlier versions tells, on by default. */
    var beep: Beep
        get() {
            val stored = prefs.getString("beepOn", null)
                ?: return if (prefs.getBoolean("beep", true)) Beep.BADGE else Beep.NONE
            return Beep.entries.firstOrNull { it.name == stored } ?: Beep.BADGE
        }
        set(v) = put("beepOn", v.name)

    var server: String?
        get() = prefs.getString("server", null)
        set(v) = put("server", v)

    var account: String?
        get() = prefs.getString("account", null)
        set(v) = put("account", v)

    /** The version of the server that last answered a call to the end. */
    var calledVersion: String?
        get() = prefs.getString("calledVersion", null)
        set(v) = put("calledVersion", v)

    /** When finished answers were last looked at, in seconds by the server's clock. */
    var alertsSeen: Long?
        get() = if (prefs.contains("alertsSeen")) prefs.getLong("alertsSeen", 0) else null
        set(v) {
            val edit = prefs.edit()
            if (v == null) edit.remove("alertsSeen") else edit.putLong("alertsSeen", v)
            edit.apply()
        }

    /** Bluetooth address of the associated badge. */
    var badge: String?
        get() = prefs.getString("badge", null)
        set(v) = put("badge", v)

    /** The version of a badge that does not speak ours, remembered while it sleeps. */
    var badgeVersion: Int?
        get() = prefs.getInt("badgeVersion", -1).takeIf { it >= 0 }
        set(v) {
            val edit = prefs.edit()
            if (v == null) edit.remove("badgeVersion") else edit.putInt("badgeVersion", v)
            edit.apply()
        }

    /** The badge had no characteristic for the voice at its last link: remembered while it sleeps. */
    var badgeWithoutVoice: Boolean
        get() = prefs.getBoolean("badgeWithoutVoice", false)
        set(v) = put("badgeWithoutVoice", v)

    var needsRepair: Boolean
        get() = prefs.getBoolean("needsRepair", false)
        set(v) = put("needsRepair", v)

    var linkOn: Boolean
        get() = prefs.getBoolean("linkOn", true)
        set(v) = put("linkOn", v)

    /** Percent. */
    var battery: Int?
        get() = prefs.getInt("battery", -1).takeIf { it in 0..100 }
        set(v) {
            val edit = prefs.edit()
            if (v == null) edit.remove("battery") else edit.putInt("battery", v)
            edit.apply()
        }

    var lastWake: Long?
        get() = if (prefs.contains("lastWake")) prefs.getLong("lastWake", 0) else null
        set(v) {
            val edit = prefs.edit()
            if (v == null) edit.remove("lastWake") else edit.putLong("lastWake", v)
            edit.apply()
        }

    /** When it happened, and what is said of it. */
    var lastError: Pair<Long, String>?
        get() {
            val text = prefs.getString("errorText", null) ?: return null
            return prefs.getLong("errorTime", 0) to text
        }
        set(v) {
            val edit = prefs.edit().putString("errorText", v?.second)
            if (v == null) edit.remove("errorTime") else edit.putLong("errorTime", v.first)
            edit.apply()
        }

    /** Whether Android was already asked for [permission]: it then tells whether it still asks. */
    fun asked(permission: String) = prefs.getBoolean("asked:$permission", false)

    fun markAsked(permissions: List<String>) =
        permissions.fold(prefs.edit()) { edit, it -> edit.putBoolean("asked:$it", true) }.apply()

    private fun put(key: String, value: String?) = prefs.edit().putString(key, value).apply()

    private fun put(key: String, value: Boolean) = prefs.edit().putBoolean(key, value).apply()

    companion object {
        /** Seconds without a word before a call ends. */
        val IDLE_CHOICES = listOf(10, 20, 40, 60)
        private const val DEFAULT_IDLE = 20
    }
}
