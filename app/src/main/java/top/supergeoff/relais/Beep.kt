package top.supergeoff.relais

import android.media.AudioManager
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

private const val BEEP_HZ = 1_000
private const val BEEP_MS = 60
/** The soft edges, which keep the beep free of clicks. */
private const val EDGE_MS = 5
private const val LEVEL = 0.5

/** The beep, PCM 16 bit mono at [rate]. */
fun beepSamples(rate: Int): ShortArray {
    val size = rate * BEEP_MS / 1000
    val edge = rate * EDGE_MS / 1000
    return ShortArray(size) { i ->
        val from = minOf(i, size - 1 - i)
        val soft = if (from < edge) (1 - cos(PI * from / edge)) / 2 else 1.0
        (sin(2 * PI * BEEP_HZ * i / rate) * soft * LEVEL * Short.MAX_VALUE).roundToInt().toShort()
    }
}

/** The output that beeps at a `start`, or null for none. An absent device is never replaced by another. */
fun beepOutput(beep: Beep, chosen: Chosen?, outputs: List<Output>, audioMode: Int): Output? {
    // The beep takes no focus: only a phone call forbids it.
    if (beep != Beep.PHONE || !mayOpen(audioMode, AudioManager.AUDIOFOCUS_REQUEST_GRANTED)) return null
    return (deviceRoute(chosen, outputs) as? Route.On)?.output
}

/** When [frame] was or will be presented, from a track timestamp ([framePosition] at [nanoTime]). */
fun presentedAt(frame: Long, framePosition: Long, nanoTime: Long, rate: Int): Long =
    nanoTime + (frame - framePosition) * 1_000_000_000 / rate
