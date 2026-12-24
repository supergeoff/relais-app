package relay.mac

import kotlin.test.Test
import kotlin.test.assertEquals
import relay.call.LineSpeaker

class SpeakerTest {
    /** Silence only: nothing is heard. */
    @Test
    fun theRealLineTakesSilence() {
        LineSpeaker(::defaultLine).use { real ->
            real.start()
            real.play(ByteArray(200 * 48))
            val end = System.nanoTime() + 8_000_000_000
            while (real.playedSamples() < 4800 && System.nanoTime() < end) Thread.sleep(10)
            assertEquals(4800, real.playedSamples())
        }
    }
}
