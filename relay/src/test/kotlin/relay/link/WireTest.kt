package relay.link

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WireTest {
    private val vectors: Map<String, ByteArray> =
        javaClass.getResource("/link-vectors.txt")!!.readText().lines()
            .filter { it.isNotBlank() && !it.startsWith("#") }
            .associate { line ->
                val (key, hex) = line.split("=")
                key to hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
            }

    private fun Reassembly.addAll(fragments: List<ByteArray>) = fragments.mapNotNull { add(it) }

    @Test
    fun matchesTheSharedVectors() {
        val reassembly = Reassembly()
        for ((name, count) in listOf("short" to 1, "long" to 3)) {
            val message = vectors.getValue("$name.message").decodeToString()
            val expected = (1..count).map { vectors.getValue("$name.fragment$it") }
            val cut = fragments(message, 247)
            assertEquals(count, cut.size)
            expected.zip(cut).forEach { (a, b) -> assertContentEquals(a, b) }
            assertEquals(listOf(message), reassembly.addAll(expected))
        }
        assertEquals(600, vectors.getValue("long.message").size)

        val frame = assertNotNull(VoiceFrame.parse(vectors.getValue("voice.frame")))
        assertEquals(listOf(7, 258, -1234, 42), listOf(frame.turn, frame.seq, frame.predictor, frame.index))
        assertContentEquals(ByteArray(160) { it.toByte() }, frame.data)
    }

    @Test
    fun accentsSurviveTheCut() {
        val message = "a" + "é€".repeat(30)
        val cut = fragments(message, 8)
        // At least one fragment starts in the middle of a character.
        assertTrue(cut.any { it[1].toInt() and 0xC0 == 0x80 })
        assertTrue(cut.all { it.size <= 8 - 3 })
        assertEquals(listOf(message), Reassembly().addAll(cut))
    }

    @Test
    fun anMtuWithoutRoomStillCutsByOneByte() {
        for (mtu in listOf(0, 4)) assertEquals(listOf("ab"), listOf(Reassembly().addAll(fragments("ab", mtu)).single()))
    }

    @Test
    fun aLostFragmentDropsOnlyItsMessage() {
        val first = fragments("abcdefghijkl", 8)
        val next = fragments("mnopqrstuvwx", 8)
        for (lost in first.indices) {
            val received = first.filterIndexed { i, _ -> i != lost } + next
            assertEquals(listOf("mnopqrstuvwx"), Reassembly().addAll(received), "lost $lost")
        }
    }

    @Test
    fun aBrokenFragmentDropsOnlyTheMessageUnderWay() {
        val good = fragments("abcdefgh", 8)
        val reassembly = Reassembly()
        for (broken in listOf(byteArrayOf(), byteArrayOf(0x01))) {
            assertNull(reassembly.add(good[0]))
            assertNull(reassembly.add(broken))
            assertNull(reassembly.add(good[1]))
        }
        assertNull(reassembly.add(byteArrayOf(0xC0.toByte(), 0xFF.toByte())))
        assertNull(reassembly.add(good[0]))
        reassembly.reset()
        assertNull(reassembly.add(good[1]))
        assertEquals(listOf("abcdefgh"), reassembly.addAll(good))
    }

    @Test
    fun aMessageOver32KiBIsDropped() {
        val reassembly = Reassembly()
        val largest = "a".repeat(Wire.MAX_MESSAGE)
        // More than 64 fragments: their number wraps.
        assertEquals(listOf(largest), reassembly.addAll(fragments(largest, 247)))
        assertEquals(emptyList(), reassembly.addAll(fragments(largest + "a", 247)))
        assertEquals(listOf("b"), reassembly.addAll(fragments("b", 247)))
    }

    @Test
    fun otherSizesAndWildIndexesAreRefused() {
        val frame = vectors.getValue("voice.frame")
        assertNull(VoiceFrame.parse(frame.copyOf(168)))
        assertNull(VoiceFrame.parse(frame.copyOf(170)))
        assertNotNull(VoiceFrame.parse(frame.clone().also { it[8] = 88 }))
        assertNull(VoiceFrame.parse(frame.clone().also { it[8] = 89 }))
    }
}
