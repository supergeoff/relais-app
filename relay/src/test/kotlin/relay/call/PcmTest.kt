package relay.call

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertTrue

private fun sine(samples: Int) = pcm(ShortArray(samples) { (10_000 * sin(2 * PI * 1000 * it / 16_000)).toInt().toShort() })

private fun pcm(values: ShortArray) = ByteArray(values.size * 2) {
    (values[it / 2].toInt() shr (8 * (it % 2))).toByte()
}

private fun samples(bytes: ByteArray) = ShortArray(bytes.size / 2) {
    ((bytes[2 * it].toInt() and 0xff) or (bytes[2 * it + 1].toInt() shl 8)).toShort()
}

class PcmTest {
    @Test
    fun durationIsKept() {
        val out = Resampler().convert(sine(16_000))
        assertTrue(abs(out.size / 2 - 24_000) <= 1, "${out.size / 2}")
    }

    @Test
    fun a1kHzSineStaysIntact() {
        samples(Resampler().convert(sine(1600))).forEachIndexed { index, value ->
            val expected = 10_000 * sin(2 * PI * 1000 * index / 24_000)
            assertTrue(abs(value - expected) < 250, "sample $index: $value, expected $expected")
        }
    }

    @Test
    fun twoBlocksJoinWithoutAStep() {
        val input = sine(1000)
        val whole = Resampler().convert(input)
        val split = Resampler()
        // Odd numbers of samples move the output phase across the cut.
        assertContentEquals(whole, split.convert(input.copyOfRange(0, 682)) + split.convert(input.copyOfRange(682, 2000)))
    }
}
