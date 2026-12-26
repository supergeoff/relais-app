package top.supergeoff.relais

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import relay.call.LineSpeaker

private const val MS = 1_000_000L

/** 20 ms of the voice at 24 kHz. */
private const val BLOCK = 480

class BadgeLineTest {
    private var now = 1_000 * MS
    private val started = now
    private val frames = mutableListOf<ByteArray>()
    private val times = mutableListOf<Long>()
    private val hushed = mutableListOf<Pair<Int, ByteArray?>>()
    private val sink = object : VoiceSink {
        override fun say(frame: ByteArray) {
            frames += frame
            times += now
        }

        override fun hush(stream: Int, stop: ByteArray?) {
            hushed += stream to stop
        }
    }

    private fun line(firstSeq: Int = 0) = BadgeLine(sink, 7, { now }, firstSeq)

    private fun seq(frame: ByteArray) = ByteBuffer.wrap(frame).order(ByteOrder.LITTLE_ENDIAN).getShort(4).toInt() and 0xFFFF

    /** Writes [samples] as [LineSpeaker] does, 5 ms at a time, and returns how many went in. */
    private fun BadgeLine.feed(samples: Int, ms: Int): Int {
        var written = 0
        repeat(ms / 5) {
            while (written < samples) {
                val length = minOf(free and 1.inv(), (samples - written) * 2)
                if (length <= 0) break
                write(ByteArray(length), 0, length)
                written += length / 2
            }
            position
            now += 5 * MS
        }
        return written
    }

    private fun after(ms: Long) {
        now = started + ms * MS
    }

    @Test
    fun framesAreNumberedInOneStream() {
        line(0xFFFE).feed(BLOCK * 4, 100)
        assertEquals(listOf(0xFFFE, 0xFFFF, 0, 1), frames.map(::seq))
        assertTrue(frames.all { it.size == 169 && it[0] == 7.toByte() })
    }

    @Test
    fun theFirstFramesArePaced() {
        line().feed(BLOCK * 100, 600)
        times.forEach { from -> assertTrue(times.count { it >= from && it < from + 60 * MS } <= 8) }
        assertEquals(8, times.count { it == started })
    }

    @Test
    fun atMost400MsAreSentAheadOfTheClock() {
        val line = line()
        // 995 ms have run when the last one is taken.
        val written = line.feed(BLOCK * 200, 1_000)
        assertTrue("$written", written in 24 * (995 + 380)..24 * (995 + 400))
    }

    @Test
    fun thePositionFollowsTheClockBehindTheBadge() {
        val line = line()
        line.write(ByteArray(BLOCK * 2 * 8), 0, BLOCK * 2 * 8)
        assertEquals(0L, line.position)
        after(220)
        assertEquals(0L, line.position)
        after(300)
        assertEquals(80 * 24L, line.position)
        after(380)
        assertEquals(160 * 24L, line.position)
        after(5_000)
        assertEquals(160 * 24L, line.position)
    }

    @Test
    fun thePositionNeverGoesBack() {
        val line = line()
        line.write(ByteArray(960), 0, 960)
        after(1_000)
        assertEquals(480L, line.position)
        // Ran dry: the badge gathers its reserve again.
        line.write(ByteArray(960), 0, 960)
        assertEquals(480L, line.position)
        after(1_240)
        assertEquals(960L, line.position)
    }

    @Test
    fun aShortHoleDoesNotMakeTheBadgeGatherItsReserveAgain() {
        val line = line()
        line.write(ByteArray(BLOCK * 2 * 8), 0, BLOCK * 2 * 8)
        // Dry for 100 ms, and nothing received for 480 ms: it does gather it again.
        after(480)
        line.write(ByteArray(BLOCK * 2 * 8), 0, BLOCK * 2 * 8)
        after(700)
        assertEquals(160 * 24L, line.position)
        after(780)
        assertEquals(240 * 24L, line.position)
    }

    @Test
    fun severalPausesDoNotLoosenThePace() {
        val line = line()
        repeat(10) {
            line.write(ByteArray(20), 0, 20)
            now += 150 * MS
            line.position
        }
        now += 1_000 * MS
        line.feed(BLOCK * 100, 600)
        times.forEach { from -> assertTrue(times.count { it >= from && it < from + 60 * MS } <= 8) }
    }

    @Test
    fun theLastPartOfABlockIsCompletedWithSilence() {
        val line = line()
        line.write(ByteArray(1_000), 0, 1_000)
        assertEquals(1, frames.size)
        after(50)
        line.position
        assertEquals(1, frames.size)
        after(150)
        line.position
        assertEquals(2, frames.size)
        after(1_000)
        assertEquals(500L, line.position)
    }

    @Test
    fun aVoiceCutShortIsStopped() {
        val line = line()
        line.write(ByteArray(BLOCK * 2 * 8), 0, BLOCK * 2 * 8)
        after(300)
        line.close()
        val (stream, stop) = hushed.single()
        assertEquals(7, stream)
        assertEquals(9, stop!!.size)
        assertEquals(8, seq(stop))
        line.close()
        assertEquals(1, hushed.size)
    }

    @Test
    fun aVoiceHeardToItsEndIsNotStopped() {
        val line = line()
        line.write(ByteArray(960), 0, 960)
        after(1_000)
        line.close()
        assertNull(hushed.single().second)
    }

    @Test
    fun aVoiceThatNeverLeftNeedsNoStop() {
        val line = line()
        line.write(ByteArray(100), 0, 100)
        line.close()
        assertNull(hushed.single().second)
        assertTrue(frames.isEmpty())
    }

    @Test
    fun aKilledLineThrowsToTheSpeakerAndStillStops() {
        val line = line()
        line.write(ByteArray(960), 0, 960)
        line.kill()
        assertThrows(IllegalStateException::class.java) { line.free }
        assertThrows(IllegalStateException::class.java) { line.position }
        line.close()
        assertEquals(9, hushed.single().second!!.size)
    }

    @Test
    fun theSpeakerHearsTheWholeVoiceAndAStopKeepsWhatWasHeard() {
        val speaker = LineSpeaker({ line() }, { now })
        fun run(ms: Int) = repeat(ms / 5) {
            speaker.step()
            now += 5 * MS
        }
        speaker.play(ByteArray(24_000 * 2 + 100))
        run(2_000)
        assertEquals(24_050L, speaker.playedSamples())
        assertEquals(51, frames.size)
        run(1_500)
        assertNull(hushed.single().second)

        speaker.play(ByteArray(24_000 * 2))
        run(520)
        speaker.stop()
        speaker.step()
        val heard = speaker.playedSamples() - 24_050
        assertTrue("$heard", heard in 24 * 280L..24 * 300L)
        assertEquals(9, hushed.last().second!!.size)
    }
}
