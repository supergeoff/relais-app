package top.supergeoff.badgeessai

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

fun vectors(): Map<String, ByteArray> =
    ProtocolTest::class.java.getResource("/essai-vectors.txt")!!.readText().lines()
        .filter { it.isNotBlank() && !it.startsWith("#") }
        .associate { line ->
            val (key, hex) = line.split("=")
            key to hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        }

class ProtocolTest {
    private val record = WakeRecord(
        n = 42, cause = 0, outcome = 0, atS = 123_456, advMs = 35, connectedMs = 480, encryptedMs = 760,
        subscribedMs = 1020, firstSentMs = 1040, sent = 3000, dropped = 7, interval = 12, phy = 2,
        battery = 87, flags = 2, bootMs = 310,
    )

    @Test
    fun theSharedRecordIsParsed() {
        assertEquals(record, WakeRecord.parse(vectors().getValue("record")))
        assertNull(WakeRecord.parse(ByteArray(27)))
    }

    @Test
    fun unsignedFieldsStayPositive() {
        val bytes = ByteArray(28) { -1 }
        val r = WakeRecord.parse(bytes)!!
        assertEquals(65535, r.n)
        assertEquals(4294967295L, r.atS)
        assertEquals(255, r.outcome)
    }

    @Test
    fun commandsAreEncodedLikeTheModel() {
        assertArrayEquals(vectors().getValue("command"), Command.Start(20, 60, true, 48).toBytes())
        assertArrayEquals(byteArrayOf(3), Command.Stop.toBytes())
        assertEquals(Command.Start(1, 10, false, 10), Command.parse(Command.Start(1, 10, false, 10).toBytes()))
        assertEquals(Command.Stop, Command.parse(byteArrayOf(3)))
        assertNull(Command.parse(byteArrayOf(2)))
    }

    @Test
    fun aVoiceBlockIsParsed() {
        val block = VoiceBlock.parse(vectors().getValue("block2"))!!
        assertEquals(1, block.seq)
        assertEquals(KIND_MIC, block.kind)
        assertEquals(160, block.data.size)
        assertNull(VoiceBlock.parse(ByteArray(165)))
    }
}
