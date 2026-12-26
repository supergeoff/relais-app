package top.supergeoff.relais

import android.media.AudioManager
import kotlin.math.abs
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
    fun aPhoneCallSilencesTheBeep() {
        listOf(AudioManager.MODE_IN_CALL, AudioManager.MODE_RINGTONE, AudioManager.MODE_IN_COMMUNICATION)
            .forEach { assertNull(output(Beep.PHONE, null, mode = it)) }
    }

    @Test
    fun theSoundIsShortAt1kHzWithSoftEdges() {
        val pcm = beepSamples(24_000)
        assertEquals(1440, pcm.size)
        val peak = pcm.maxOf { abs(it.toInt()) }
        assertTrue(peak in 8_000..Short.MAX_VALUE.toInt())
        // The first and last millisecond are far below the middle.
        assertTrue(pcm.take(24).all { abs(it.toInt()) < peak / 4 })
        assertTrue(pcm.takeLast(24).all { abs(it.toInt()) < peak / 4 })
        // 60 periods of 1 kHz: two changes of sign each.
        val changes = (1 until pcm.size).count { pcm[it - 1] < 0 != pcm[it] < 0 }
        assertTrue(changes in 117..121)
    }

    @Test
    fun theFirstSampleIsDatedFromATimestamp() {
        // Frame 960 was presented at 1 s: frame 480, 20 ms earlier.
        assertEquals(980_000_000, presentedAt(frame = 480, framePosition = 960, nanoTime = 1_000_000_000, rate = 24_000))
        assertEquals(1_010_000_000, presentedAt(frame = 1200, framePosition = 960, nanoTime = 1_000_000_000, rate = 24_000))
    }
}
