package relay.link

import kotlin.test.assertEquals
import org.junit.Test

class SpeakerFrameTest {
    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }

    /** Two blocks in a row, as written by the codec and the layout of model/src of the firmware. */
    @Test
    fun framesAreThoseOfTheBadge() {
        val codec = Adpcm()
        val frames = listOf(0xFFFF, 0).mapIndexed { n, seq ->
            val pcm = ShortArray(Adpcm.BLOCK_SAMPLES) { (((n * Adpcm.BLOCK_SAMPLES + it) * 1000 % 16000) - 8000).toShort() }
            hex(speakerFrame(0x04030201, seq, codec, pcm))
        }
        assertEquals(
            listOf(
                "01020304ffff000000ffffff4c43333443ff0c000101111121ff19000010100111ff00000000101001df00000001101111ff80000100101001df00000001011120ff80100000101010df00000001101111ff80000100101001df00000001101111ff80100000101010df00000001101111ff80000100101001df00000001101111ff80100000101010df00000001101111ff80000100101001df00000001101111ff80100000101010",
                "010203040000701a3edf00000001101111ff80000100101001df00000001101111ff80100000101010df00000001101111ff80000100101001df00000001101111ff80100000101010df00000001101111ff80000100101001df00000001101111ff80100000101010df00000001101111ff80000100101001df00000001101111ff80100000101010df00000001101111ff80000100101001df00000001101111ff80100000101010",
            ),
            frames,
        )
    }

    @Test
    fun aStopIsAHeaderAlone() {
        assertEquals("040302012a00000000", hex(speakerStop(0x01020304, 42)))
    }

    @Test
    fun theCharacteristicOfTheVoiceOfTheAnswer() {
        assertEquals("6f1d0005-5b0e-4c55-9d0a-3f2b7c1e8a40", Wire.SPEAKER.toString())
    }
}
