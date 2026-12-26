package relay.call

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * PCM 16 bit mono, 16 kHz to 24 kHz, block after block. Linear interpolation is enough for speech
 * that the server only transcribes.
 */
class Resampler {
    private var read = 0L
    private var written = 0L
    private var previous = 0

    fun convert(pcm16k: ByteArray): ByteArray {
        require(pcm16k.size % 2 == 0) { "half a sample" }
        val out = ByteArray((pcm16k.size / 2 * 3 / 2 + 2) * 2)
        var size = 0
        for (index in pcm16k.indices step 2) {
            val sample = (pcm16k[index].toInt() and 0xff) or (pcm16k[index + 1].toInt() shl 8)
            // Positions are counted in thirds of an input sample: an output sample is two thirds long.
            while (written * 2 <= read * 3) {
                val third = (written * 2 - (read - 1) * 3).toInt()
                val value = previous + (sample - previous) * third / 3
                out[size++] = value.toByte()
                out[size++] = (value shr 8).toByte()
                written++
            }
            previous = sample
            read++
        }
        return out.copyOf(size)
    }
}

/** Taps of the low-pass filter, at 48 kHz. */
private const val TAPS = 144

/**
 * A windowed sinc that cuts at 7.1 kHz: flat up to 6 kHz, and nothing left above 8 kHz to fold back. Its
 * gain of 2 makes up for the zeros between the samples at 48 kHz.
 */
private val LOW_PASS = DoubleArray(TAPS) {
    val x = it - (TAPS - 1) / 2.0
    val cut = 2 * 7_100.0 / 48_000
    val turn = 2 * PI * it / (TAPS - 1)
    val blackman = 0.42 - 0.5 * cos(turn) + 0.08 * cos(2 * turn)
    2 * sin(PI * cut * x) / (PI * x) * blackman
}

/**
 * PCM 16 bit mono, 24 kHz to 16 kHz, block after block: twice as many samples, filtered, and one in
 * three kept.
 */
class Downsampler {
    /** The last samples read, as many as the filter looks at. */
    private val past = ShortArray(TAPS / 2 + 1)
    private var read = 0L
    private var written = 0L

    fun convert(pcm24k: ByteArray, offset: Int, length: Int): ShortArray {
        require(length % 2 == 0) { "half a sample" }
        val out = ShortArray(length / 3 + 2)
        var size = 0
        for (at in offset until offset + length step 2) {
            past[(read % past.size).toInt()] = ((pcm24k[at].toInt() and 0xff) or (pcm24k[at + 1].toInt() shl 8)).toShort()
            read++
            // Positions are counted at 48 kHz: an output sample is three of them long.
            while (written * 3 < read * 2) out[size++] = filtered(written++ * 3)
        }
        return out.copyOf(size)
    }

    private fun filtered(position: Long): Short {
        var sum = 0.0
        // Only the even positions hold a sample.
        for (tap in (position % 2).toInt() until TAPS step 2) {
            val index = (position - tap) / 2
            if (position >= tap) sum += LOW_PASS[tap] * past[(index % past.size).toInt()]
        }
        return sum.roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
    }

    /** What the filter still holds of the last samples; then it starts anew. */
    fun end(): ShortArray {
        val rest = convert(ByteArray(TAPS), 0, TAPS)
        past.fill(0)
        read = 0
        written = 0
        return rest
    }
}
