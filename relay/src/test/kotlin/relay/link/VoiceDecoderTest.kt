package relay.link

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private const val BLOCK = 640

class VoiceDecoderTest {
    private val data = ByteArray(160) { 0x17 }
    private val decoder = VoiceDecoder()

    private fun decode(seq: Int, turn: Int = 1) = decoder.decode(VoiceFrame(turn, seq, 100, 20, data))

    /** The block alone, as PCM little-endian. */
    private val block: ByteArray = Adpcm(100, 20).decode(data)
        .flatMap { listOf(it.toInt().toByte(), (it.toInt() shr 8).toByte()) }.toByteArray()

    private fun assertSilenceThenBlock(blocks: Int, pcm: ByteArray) {
        assertEquals((blocks + 1) * BLOCK, pcm.size)
        assertTrue(pcm.take(blocks * BLOCK).all { it == 0.toByte() })
        assertContentEquals(block, pcm.copyOfRange(blocks * BLOCK, pcm.size))
    }

    @Test
    fun threeLostFramesGive60MillisecondsOfSilence() {
        assertSilenceThenBlock(0, decode(0))
        assertSilenceThenBlock(3, decode(4))
        assertSilenceThenBlock(0, decode(5))
    }

    @Test
    fun aLongGapIsLimitedToOneSecond() {
        decode(0)
        assertSilenceThenBlock(50, decode(200))
        assertSilenceThenBlock(0, decode(201))
    }

    @Test
    fun aNewTurnStartsWithoutSilence() {
        decode(0)
        decode(1)
        assertSilenceThenBlock(0, decode(0, turn = 2))
        assertSilenceThenBlock(0, decode(1, turn = 2))
    }

    @Test
    fun seqWrapsAt65536() {
        decode(65534)
        assertSilenceThenBlock(0, decode(65535))
        assertSilenceThenBlock(0, decode(0))
        decode(65535)
        assertSilenceThenBlock(2, decode(2))
    }

    @Test
    fun aFrameFromBehindIsNotAGap() {
        decode(5)
        assertSilenceThenBlock(0, decode(3))
    }
}
