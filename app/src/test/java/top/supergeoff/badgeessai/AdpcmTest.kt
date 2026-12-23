package top.supergeoff.badgeessai

import org.junit.Assert.assertArrayEquals
import org.junit.Test

class AdpcmTest {
    private fun pcm(bytes: ByteArray) =
        ShortArray(bytes.size / 2) { ((bytes[2 * it].toInt() and 255) or (bytes[2 * it + 1].toInt() shl 8)).toShort() }

    @Test
    fun theSharedVectorsGiveTheSameBytes() {
        val v = vectors()
        val encoder = Adpcm()
        for (n in 1..3) {
            val before = encoder.copy()
            val data = encoder.encode(pcm(v.getValue("pcm$n")))
            val block = VoiceBlock.parse(v.getValue("block$n"))!!
            assertArrayEquals(block.data, data)
            assertArrayEquals(intArrayOf(block.predictor, block.index), intArrayOf(before.predictor, before.index))
            // Each block decodes alone from the state it carries.
            val decoder = Adpcm(block.predictor, block.index)
            assertArrayEquals(pcm(v.getValue("decoded$n")), decoder.decode(block.data))
        }
    }

    @Test
    fun aWildIndexDoesNotOverflow() {
        Adpcm(-32768, 255).decode(ByteArray(160) { -1 })
    }
}
