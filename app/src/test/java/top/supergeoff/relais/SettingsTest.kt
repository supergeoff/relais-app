package top.supergeoff.relais

import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Preferences in memory, where a change is seen as soon as it is applied. */
internal class MemoryPreferences : SharedPreferences {
    private val values = HashMap<String, Any>()

    override fun getAll() = values
    override fun contains(key: String) = key in values
    override fun getString(key: String, fallback: String?) = values[key] as String? ?: fallback
    override fun getInt(key: String, fallback: Int) = values[key] as Int? ?: fallback
    override fun getLong(key: String, fallback: Long) = values[key] as Long? ?: fallback
    override fun getBoolean(key: String, fallback: Boolean) = values[key] as Boolean? ?: fallback
    override fun getFloat(key: String, fallback: Float) = values[key] as Float? ?: fallback

    @Suppress("UNCHECKED_CAST")
    override fun getStringSet(key: String, fallback: MutableSet<String>?) = values[key] as MutableSet<String>? ?: fallback

    override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener) = Unit
    override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener) = Unit

    override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
        private val changes = ArrayList<() -> Unit>()
        private fun put(key: String, value: Any?) = apply {
            changes += { if (value == null) values.remove(key) else values[key] = value }
        }

        override fun putString(key: String, value: String?) = put(key, value)
        override fun putStringSet(key: String, value: MutableSet<String>?) = put(key, value)
        override fun putInt(key: String, value: Int) = put(key, value)
        override fun putLong(key: String, value: Long) = put(key, value)
        override fun putFloat(key: String, value: Float) = put(key, value)
        override fun putBoolean(key: String, value: Boolean) = put(key, value)
        override fun remove(key: String) = put(key, null)
        override fun clear() = apply { changes += { values.clear() } }
        override fun commit() = true.also { apply() }
        override fun apply() {
            changes.forEach { it() }
            changes.clear()
        }
    }
}

class SettingsTest {
    @Test
    fun theDateOfTheLastLookIsKept() {
        val preferences = MemoryPreferences()
        assertNull(Settings(preferences).alertsSeen)
        Settings(preferences).alertsSeen = 1_700_000_000
        assertEquals(1_700_000_000L, Settings(preferences).alertsSeen)
        Settings(preferences).alertsSeen = null
        assertTrue(preferences.all.isEmpty())
    }

    private val prefs = MemoryPreferences()
    private val settings = Settings(prefs)

    @Test
    fun theDefaults() {
        assertNull(settings.model)
        assertEquals(Answer.SILENT, settings.answer)
        assertNull(settings.device)
        assertEquals(20, settings.idleSeconds)
        assertEquals(Beep.BADGE, settings.beep)
        assertTrue(settings.linkOn)
        assertFalse(settings.needsRepair)
        assertNull(settings.server)
        assertNull(settings.account)
        assertNull(settings.calledVersion)
        assertNull(settings.badge)
        assertNull(settings.battery)
        assertNull(settings.lastWake)
        assertNull(settings.lastError)
        assertEquals(listOf(10, 20, 40, 60), Settings.IDLE_CHOICES)
    }

    @Test
    fun whatIsSetIsReadBack() {
        settings.model = "model"
        settings.answer = Answer.PHONE
        settings.device = Chosen("address", "Earphones")
        settings.idleSeconds = 60
        settings.beep = Beep.PHONE
        settings.server = "https://webui.example.test"
        settings.account = "Name"
        settings.calledVersion = "0.14.3"
        settings.badge = "badge address"
        settings.needsRepair = true
        settings.linkOn = false
        settings.battery = 0
        settings.lastWake = 5L
        settings.lastError = 7L to "Failure"

        val again = Settings(prefs)
        assertEquals("model", again.model)
        assertEquals("0.14.3", again.calledVersion)
        assertEquals(Answer.PHONE, again.answer)
        assertEquals(Chosen("address", "Earphones"), again.device)
        assertEquals(60, again.idleSeconds)
        assertEquals(Beep.PHONE, again.beep)
        assertEquals("https://webui.example.test", again.server)
        assertEquals("Name", again.account)
        assertEquals("badge address", again.badge)
        assertTrue(again.needsRepair)
        assertFalse(again.linkOn)
        assertEquals(0, again.battery)
        assertEquals(5L, again.lastWake)
        assertEquals(7L to "Failure", again.lastError)
    }

    /** The keys of the earlier versions: the mode and the switch of the beep. */
    @Test
    fun theOldSettingsAreTakenOver() {
        prefs.edit().putString("mode", "LOUD").putBoolean("beep", true).apply()
        assertEquals(Answer.PHONE, settings.answer)
        assertEquals(Beep.BADGE, settings.beep)
        prefs.edit().putString("mode", "DISCREET").putBoolean("beep", false).apply()
        assertEquals(Answer.SILENT, settings.answer)
        assertEquals(Beep.NONE, settings.beep)
    }

    @Test
    fun aNewChoiceWinsOverTheOldSettings() {
        prefs.edit().putString("mode", "LOUD").putBoolean("beep", false).apply()
        settings.answer = Answer.SILENT
        settings.beep = Beep.PHONE
        assertEquals(Answer.SILENT, Settings(prefs).answer)
        assertEquals(Beep.PHONE, Settings(prefs).beep)
    }

    @Test
    fun aPermissionAskedOnceIsRemembered() {
        assertFalse(settings.asked("nearby"))
        settings.markAsked(listOf("nearby"))
        assertTrue(Settings(prefs).asked("nearby"))
        assertFalse(settings.asked("microphone"))
    }

    @Test
    fun aMaskedAddressStoredEarlierIsReadAsHidden() {
        settings.device = Chosen("XX:XX:XX:XX:EE:FF", "Earphones")
        assertEquals(Chosen("", "Earphones"), settings.device)
    }

    @Test
    fun nullRemovesAValue() {
        settings.device = Chosen("address", "Earphones")
        settings.battery = 50
        settings.lastWake = 5L
        settings.lastError = 7L to "Failure"
        settings.badge = "badge address"
        settings.device = null
        settings.battery = null
        settings.lastWake = null
        settings.lastError = null
        settings.badge = null
        assertNull(settings.device)
        assertNull(settings.battery)
        assertNull(settings.lastWake)
        assertNull(settings.lastError)
        assertNull(settings.badge)
        assertEquals(emptyMap<String, Any>(), prefs.all)
    }

    @Test
    fun unknownValuesFallBackToTheDefaults() {
        prefs.edit().putString("mode", "SHOUTING").putInt("idleSeconds", 7).putInt("battery", 200).apply()
        assertEquals(Answer.SILENT, settings.answer)
        prefs.edit().putString("answer", "SHOUTING").putString("beepOn", "EVERYWHERE").apply()
        assertEquals(Answer.SILENT, settings.answer)
        assertEquals(Beep.BADGE, settings.beep)
        assertEquals(20, settings.idleSeconds)
        assertNull(settings.battery)
    }
}
