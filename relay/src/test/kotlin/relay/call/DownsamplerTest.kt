package relay.call

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.Test

class DownsamplerTest {
    private fun tone(hz: Int, samples: Int = 24_000): ByteArray {
        val bytes = ByteBuffer.allocate(samples * 2).order(ByteOrder.LITTLE_ENDIAN)
        repeat(samples) { bytes.putShort((10_000 * sin(2 * PI * hz * it / 24_000)).toInt().toShort()) }
        return bytes.array()
    }

    /** Without the edges, where the filter fills and empties. */
    private fun level(pcm: ShortArray) =
        sqrt(pcm.drop(200).dropLast(200).sumOf { it.toDouble() * it } / (pcm.size - 400))

    private fun convert(pcm: ByteArray) = Downsampler().convert(pcm, 0, pcm.size)

    @Test
    fun twoSamplesForThree() {
        assertEquals(16_000, convert(tone(440)).size)
    }

    @Test
    fun aToneOfTheVoiceIsKept() {
        listOf(300, 1_000, 3_000, 5_500).forEach {
            val level = level(convert(tone(it)))
            assertTrue(level in 6_700.0..7_400.0, "$it Hz: $level")
        }
    }

    @Test
    fun aToneAbove8kHzIsRemoved() {
        listOf(8_500, 9_000, 11_000).forEach {
            val level = level(convert(tone(it)))
            assertTrue(level < 100, "$it Hz: $level")
        }
    }

    @Test
    fun blocksOfAnySizeGiveTheSameSound() {
        val pcm = tone(1_000, 4_000)
        val cut = Downsampler()
        var at = 0
        val parts = mutableListOf<Short>()
        for (size in generateSequence(1) { it % 97 + 1 }) {
            if (at >= pcm.size) break
            val length = minOf(size * 2, pcm.size - at)
            parts += cut.convert(pcm, at, length).toList()
            at += length
        }
        assertContentEquals(convert(pcm), parts.toShortArray())
    }

    @Test
    fun theEndGivesWhatTheFilterStillHolds() {
        val down = Downsampler()
        val pcm = ByteArray(960).also { it[958] = 0xff.toByte(); it[959] = 0x3f }
        val before = down.convert(pcm, 0, pcm.size)
        assertTrue(before.all { it.toInt() == 0 || kotlin.math.abs(it.toInt()) < 600 })
        assertTrue(down.end().any { it > 3_000 })
        // Then it starts anew.
        assertTrue(down.convert(ByteArray(960), 0, 960).all { it.toInt() == 0 })
    }
}
