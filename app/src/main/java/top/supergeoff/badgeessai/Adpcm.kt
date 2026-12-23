package top.supergeoff.badgeessai

/** IMA ADPCM by blocks of 320 samples, low nibble first. Mirrors model/src/adpcm.rs. */
data class Adpcm(var predictor: Int = 0, var index: Int = 0) {
    fun encode(pcm: ShortArray): ByteArray {
        require(pcm.size == BLOCK_SAMPLES)
        return ByteArray(BLOCK_BYTES) {
            val low = encodeSample(pcm[2 * it].toInt())
            (low or (encodeSample(pcm[2 * it + 1].toInt()) shl 4)).toByte()
        }
    }

    fun decode(data: ByteArray): ShortArray {
        require(data.size == BLOCK_BYTES)
        val pcm = ShortArray(BLOCK_SAMPLES)
        for (i in data.indices) {
            val byte = data[i].toInt()
            pcm[2 * i] = decodeSample(byte and 15)
            pcm[2 * i + 1] = decodeSample((byte shr 4) and 15)
        }
        return pcm
    }

    private fun step(): Int {
        index = index.coerceIn(0, MAX_INDEX)
        return STEPS[index]
    }

    private fun encodeSample(sample: Int): Int {
        var step = step()
        var diff = sample - predictor
        var code = 0
        if (diff < 0) {
            code = 8
            diff = -diff
        }
        for (bit in intArrayOf(4, 2, 1)) {
            if (diff >= step) {
                code = code or bit
                diff -= step
            }
            step = step shr 1
        }
        // The encoder follows the decoder, so that both keep the same state.
        decodeSample(code)
        return code
    }

    private fun decodeSample(code: Int): Short {
        val step = step()
        var diff = step shr 3
        if (code and 4 != 0) diff += step
        if (code and 2 != 0) diff += step shr 1
        if (code and 1 != 0) diff += step shr 2
        if (code and 8 != 0) diff = -diff
        predictor = (predictor + diff).coerceIn(-32768, 32767)
        index = (index + INDEX_MOVES[code and 7]).coerceIn(0, MAX_INDEX)
        return predictor.toShort()
    }

    companion object {
        const val BLOCK_SAMPLES = 320
        const val BLOCK_BYTES = BLOCK_SAMPLES / 2
        private const val MAX_INDEX = 88
        private val INDEX_MOVES = intArrayOf(-1, -1, -1, -1, 2, 4, 6, 8)
        private val STEPS = intArrayOf(
            7, 8, 9, 10, 11, 12, 13, 14, 16, 17, 19, 21, 23, 25, 28, 31, 34, 37, 41, 45, 50, 55, 60, 66,
            73, 80, 88, 97, 107, 118, 130, 143, 157, 173, 190, 209, 230, 253, 279, 307, 337, 371, 408, 449,
            494, 544, 598, 658, 724, 796, 876, 963, 1060, 1166, 1282, 1411, 1552, 1707, 1878, 2066, 2272,
            2499, 2749, 3024, 3327, 3660, 4026, 4428, 4871, 5358, 5894, 6484, 7132, 7845, 8630, 9493,
            10442, 11487, 12635, 13899, 15289, 16818, 18500, 20350, 22385, 24623, 27086, 29794, 32767,
        )
    }
}
