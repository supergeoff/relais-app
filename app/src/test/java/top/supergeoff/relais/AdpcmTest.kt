package top.supergeoff.relais

import org.junit.Assert.assertArrayEquals
import org.junit.Test

class AdpcmTest {
    private fun vectors(): Map<String, ByteArray> =
        javaClass.getResource("/adpcm-vectors.txt")!!.readText().lines()
            .filter { it.isNotBlank() && !it.startsWith("#") }
            .associate { line ->
                val (key, hex) = line.split("=")
                key to hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
            }

    private fun pcm(bytes: ByteArray) =
        ShortArray(bytes.size / 2) { ((bytes[2 * it].toInt() and 255) or (bytes[2 * it + 1].toInt() shl 8)).toShort() }

    @Test
    fun theSharedVectorsGiveTheSameBytes() {
        val v = vectors()
        val encoder = Adpcm()
        for (n in 1..3) {
            val before = encoder.copy()
            val data = encoder.encode(pcm(v.getValue("pcm$n")))
            val block = v.getValue("block$n")
            val predictor = pcm(block.copyOfRange(2, 4))[0].toInt()
            val index = block[4].toInt() and 255
            val sent = block.copyOfRange(6, block.size)
            assertArrayEquals(sent, data)
            assertArrayEquals(intArrayOf(predictor, index), intArrayOf(before.predictor, before.index))
            // Each block decodes alone from the state it carries.
            assertArrayEquals(pcm(v.getValue("decoded$n")), Adpcm(predictor, index).decode(sent))
        }
    }

    @Test
    fun aWildIndexDoesNotOverflow() {
        Adpcm(-32768, 255).decode(ByteArray(160) { -1 })
    }
}
