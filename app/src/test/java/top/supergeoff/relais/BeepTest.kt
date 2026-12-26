package top.supergeoff.relais

import android.media.AudioManager
import java.io.File
import kotlin.math.abs
import org.junit.Assert.assertFalse
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BeepTest {
    private val phone = Output(1, Kind.PHONE, "", "Phone")
    private val buds = Output(2, Kind.EARPHONES, "AA", "Buds")
    private val outputs = listOf(phone, buds)

    private fun output(beep: Beep, chosen: Chosen?, found: List<Output> = outputs, mode: Int = AudioManager.MODE_NORMAL) =
        beepOutput(beep, chosen, found, mode)

    @Test
    fun theBeepComesFromTheChosenDevice() {
        assertEquals(phone, output(Beep.PHONE, null))
        assertEquals(buds, output(Beep.PHONE, Chosen("AA", "Buds")))
    }

    @Test
    fun onlyTheSettingOfThePhoneBeeps() {
        assertNull(output(Beep.NONE, null))
        assertNull(output(Beep.BADGE, null))
    }

    @Test
    fun anAbsentDeviceIsNotReplacedByAnother() =
        assertNull(output(Beep.PHONE, Chosen("AA", "Buds"), listOf(phone)))

    @Test
    fun aChimeStopsWhenItsDeviceOrThePhoneIsTaken() {
        assertFalse(chimeStops(true, AudioManager.MODE_NORMAL))
        // Not known for a moment: the routing was confirmed before.
        assertFalse(chimeStops(null, AudioManager.MODE_NORMAL))
        assertTrue(chimeStops(false, AudioManager.MODE_NORMAL))
        listOf(AudioManager.MODE_RINGTONE, AudioManager.MODE_IN_CALL, AudioManager.MODE_IN_COMMUNICATION)
            .forEach { assertTrue(chimeStops(true, it)) }
    }

    @Test
    fun aPhoneCallSilencesTheBeep() {
        listOf(AudioManager.MODE_IN_CALL, AudioManager.MODE_RINGTONE, AudioManager.MODE_IN_COMMUNICATION)
            .forEach { assertNull(output(Beep.PHONE, null, mode = it)) }
    }

    @Test
    fun theSamplesAreLittleEndianWithAFixedGain() {
        // 1, -1 and the peak of the files.
        val raw = byteArrayOf(1, 0, -1, -1, 0, 16)
        assertArrayEquals(shortArrayOf(4, -4, 16_384), chimeSamples(raw))
    }

    @Test
    fun theThreeChimesPeakAroundSixteenThousandOnThePhone() {
        val lengths = mapOf("open" to 200, "sent" to 600, "cancelled" to 560)
        lengths.forEach { (name, ms) ->
            val pcm = chimeSamples(File("src/main/res/raw/$name.pcm").readBytes())
            assertEquals(name, ms * CHIME_RATE / 1000, pcm.size)
            assertTrue(name, pcm.maxOf { abs(it.toInt()) } in 15_000..17_000)
        }
    }

    @Test
    fun theFirstSampleIsDatedFromATimestamp() {
        // Frame 960 was presented at 1 s: frame 480, 20 ms earlier.
        assertEquals(980_000_000, presentedAt(frame = 480, framePosition = 960, nanoTime = 1_000_000_000, rate = 24_000))
        assertEquals(1_010_000_000, presentedAt(frame = 1200, framePosition = 960, nanoTime = 1_000_000_000, rate = 24_000))
    }
}
