package top.supergeoff.relais

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import top.supergeoff.relais.ui.Fix
import top.supergeoff.relais.ui.Health
import top.supergeoff.relais.ui.NoticeText
import top.supergeoff.relais.ui.Tone
import top.supergeoff.relais.ui.fixLabel
import top.supergeoff.relais.ui.healthNotice
import top.supergeoff.relais.ui.healthSummary

class HealthTest {
    private val good = Health(bluetooth = true, notifications = true, battery = true)

    @Test
    fun nothingToSayWhenTheThreeSettingsAreRight() {
        assertNull(healthNotice(good))
        assertEquals("Réglages du téléphone", healthSummary(good))
    }

    @Test
    fun eachWrongSettingHasItsButton() {
        val expected = mapOf(
            good.copy(bluetooth = false) to NoticeText("Autorise les appareils à proximité.", Tone.WARNING, Fix.BLUETOOTH),
            good.copy(notifications = false) to NoticeText("Autorise les notifications.", Tone.WARNING, Fix.NOTIFICATIONS),
            good.copy(battery = false) to NoticeText(
                "L'économiseur de batterie peut couper la liaison avec le badge.", Tone.WARNING, Fix.BATTERY,
            ),
        )
        expected.forEach { (health, notice) ->
            assertEquals(notice, healthNotice(health))
            assertEquals("Corriger", fixLabel(notice.fix!!))
            assertEquals("Un réglage est à corriger", healthSummary(health))
        }
    }

    @Test
    fun theOtherButtons() {
        assertEquals("Associer", fixLabel(Fix.ASSOCIATE))
        assertEquals("Essayer un appel", fixLabel(Fix.TRY_CALL))
    }
}
