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
    var broken = false
    override fun write(pcm: ByteArray, offset: Int, length: Int) {
        check(!broken) { "secret device" }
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
        speaker.step()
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
    fun aVoiceWhoseLineStopsIsFinishedWithoutAnOutput() = test {
        speaker.play(millis(250))
        speaker.step()
        lines[0].play(1000)
        speaker.step()
        advance(2_100)
        assertTrue(lines[0].closed)
        // What the lost line held counts as heard: the count reaches the end all the same.
        assertEquals(3400, speaker.playedSamples())
        repeat(3) { advance(100) }
        assertEquals(1, lines.size, "another stuck line would cost 2 s each 100 ms")
        assertEquals(6000, speaker.playedSamples())
        assertEquals(1, idles)
        // The next voice tries the output again.
        speaker.play(millis(50))
        speaker.step()
        assertEquals(2, lines.size)
    }

    @Test
    fun nothingIsSaidIdleWhileTheLineStillPlays() = test {
        speaker.play(millis(50))
        speaker.step()
        advance(100)
        lines[0].play(600)
        advance(100)
        assertEquals(0, idles)
        lines[0].play()
        advance(100)
        assertEquals(1, idles)
    }

    @Test
    fun aLineLostWithNothingLeftToGiveIsSaidIdle() = test {
        speaker.play(millis(50))
        speaker.step()
        advance(2_100)
        assertEquals(1, idles)
        assertEquals(1200, speaker.playedSamples())
    }

    @Test
    fun aLineThatThrowsIsLost() = test {
        speaker.play(millis(50))
        speaker.step()
        lines[0].broken = true
        speaker.play(millis(50))
        speaker.step()
        assertTrue(lines[0].closed)
        repeat(3) { advance(100) }
        assertEquals(2400, speaker.playedSamples())
        assertEquals(1, idles)
    }

    @Test
    fun anOutputThatOpensOrClosesSlowlyHoldsNobody() {
        val opening = java.util.concurrent.CountDownLatch(1)
        val closing = java.util.concurrent.CountDownLatch(1)
        var inside = java.util.concurrent.CountDownLatch(1)
        val slow = MacSpeaker({
            inside.countDown()
            opening.await()
            object : AudioLine {
                override val free = 4800
                override val position = 0L
                override fun write(pcm: ByteArray, offset: Int, length: Int) {}
                override fun close() {
                    inside.countDown()
                    closing.await()
                }
            }
        })
        fun quickly(action: () -> Unit) =
            java.util.concurrent.CompletableFuture.runAsync(action).get(2, java.util.concurrent.TimeUnit.SECONDS)
        try {
            slow.start()
            slow.play(millis(50))
            assertTrue(inside.await(2, java.util.concurrent.TimeUnit.SECONDS))
            quickly { slow.play(millis(50)); slow.playedSamples() }
            opening.countDown()
            Thread.sleep(100)
            inside = java.util.concurrent.CountDownLatch(1)
            quickly { slow.stop() }
            assertTrue(inside.await(2, java.util.concurrent.TimeUnit.SECONDS))
            quickly { slow.play(millis(50)); slow.playedSamples(); slow.stop() }
        } finally {
            opening.countDown()
            closing.countDown()
            slow.close()
        }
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
