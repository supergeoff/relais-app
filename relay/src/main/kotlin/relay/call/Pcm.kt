package relay.call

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
