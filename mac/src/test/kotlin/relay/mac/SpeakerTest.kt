package relay.mac

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

/** 100 ms of buffer; it plays only when the test says so. */
private class Line : AudioLine {
    var written = 0L
    override var position = 0L
    var closed = false
    override val free get() = ((2400 - (written - position)) * 2).toInt()
    override fun write(pcm: ByteArray, offset: Int, length: Int) {
        assertTrue(length <= free, "the write would block")
        written += length / 2
    }
    override fun close() {
        closed = true
    }
    fun play(samples: Long = written - position) {
        position += samples
    }
}

private fun millis(value: Int) = ByteArray(value * 48)

class SpeakerTest {
    private val lines = mutableListOf<Line>()
    private var output = true
    private var now = 0L
    private var idles = 0
    private val speaker = MacSpeaker({ if (output) Line().also(lines::add) else null }, { now })

    private fun test(body: () -> Unit) = runBlocking {
        val count = launch(Dispatchers.Unconfined, CoroutineStart.UNDISPATCHED) { speaker.idle.collect { idles++ } }
        body()
        count.cancel()
    }

    private fun advance(value: Int) {
        now += value * 1_000_000L
        speaker.step()
    }

    @Test
    fun thePositionOfTheLineIsWhatWasHeard() = test {
        speaker.play(millis(250))
        speaker.step()
        assertEquals(2400, lines[0].written)
        assertEquals(0, speaker.playedSamples())
        lines[0].play(1000)
        assertEquals(1000, speaker.playedSamples())
        repeat(3) {
            lines[0].play()
            advance(100)
        }
        assertEquals(6000, speaker.playedSamples())
        assertEquals(1, idles)
        advance(100)
        assertEquals(1, idles)
    }

    @Test
    fun stopDropsWhatWaitsAndTheCountNeverGoesBack() = test {
        speaker.play(millis(250))
        speaker.step()
        lines[0].play(1000)
        speaker.stop()
        assertTrue(lines[0].closed)
        assertEquals(1000, speaker.playedSamples())
        speaker.play(millis(50))
        speaker.step()
        assertEquals(1000, speaker.playedSamples())
        lines[1].play(200)
        assertEquals(1200, speaker.playedSamples())
        lines[1].play()
        speaker.step()
        assertEquals(2200, speaker.playedSamples())
        assertEquals(1, idles)
    }

    @Test
    fun aLineThatStopsIsLeftAndWhatWaitsGoesToANewOne() = test {
        speaker.play(millis(250))
        speaker.step()
        lines[0].play(1000)
        speaker.step()
        advance(2_100)
        assertTrue(lines[0].closed)
        // What the lost line held counts as heard: the count reaches the end all the same.
        assertEquals(3400, speaker.playedSamples())
        speaker.step()
        repeat(2) {
            lines[1].play()
            advance(100)
        }
        assertEquals(6000, speaker.playedSamples())
        assertEquals(1, idles)
    }

    @Test
    fun aLineThatGoesBackDoesNotMoveTheCountBack() = test {
        speaker.play(millis(50))
        speaker.step()
        lines[0].play(1000)
        assertEquals(1000, speaker.playedSamples())
        lines[0].position = 10
        assertEquals(1000, speaker.playedSamples())
    }

    @Test
    fun theLineIsOpenedAgainAfterASilenceSoThatTheOutputCanChange() = test {
        speaker.play(millis(50))
        speaker.step()
        lines[0].play()
        speaker.step()
        advance(1_100)
        assertTrue(lines[0].closed)
        speaker.play(millis(50))
        speaker.step()
        assertEquals(2, lines.size)
        assertEquals(1200, speaker.playedSamples())
    }

    @Test
    fun withoutAnOutputTheSoundIsConsumedAtItsPace() = test {
        output = false
        speaker.play(millis(250))
        speaker.step()
        assertEquals(0, speaker.playedSamples())
        advance(50)
        assertEquals(1200, speaker.playedSamples())
        repeat(10) { advance(50) }
        assertEquals(6000, speaker.playedSamples())
        assertEquals(1, idles)
    }

    @Test
    fun theOutputIsLookedForAgainAfterAWhile() {
        var present = true
        var looks = 0
        val watched = MacSpeaker({ null }, { now }) { looks++; present }
        assertTrue(watched.available)
        present = false
        assertTrue(watched.available)
        assertEquals(1, looks)
        now += 2_000_000_000L
        assertTrue(!watched.available)
    }

    /** Silence only: nothing is heard. */
    @Test
    fun theRealLineTakesSilence() {
        MacSpeaker(::defaultLine).use { real ->
            real.start()
            real.play(millis(200))
            val end = System.nanoTime() + 8_000_000_000
            while (real.playedSamples() < 4800 && System.nanoTime() < end) Thread.sleep(10)
            assertEquals(4800, real.playedSamples())
        }
    }
}
