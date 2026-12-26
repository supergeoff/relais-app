package top.supergeoff.relais

import android.media.AudioManager
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** The rate of the three chimes of `res/raw`, PCM 16 bit mono little endian. */
const val CHIME_RATE = 16_000

/** The files peak at 4096, set for the small amplifier of the badge: the phone plays them near 16000. */
private const val GAIN = 4

/** The samples of a chime file, as played on the phone. */
fun chimeSamples(raw: ByteArray): ShortArray {
    val read = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
    return ShortArray(read.remaining()) {
        (read.get(it) * GAIN).coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
    }
}

/** The output of the chimes of « Bip », or null for none. An absent device is never replaced by another. */
fun beepOutput(beep: Beep, chosen: Chosen?, outputs: List<Output>, audioMode: Int): Output? {
    // The beep takes no focus: only a phone call forbids it.
    if (beep != Beep.PHONE || !mayOpen(audioMode, AudioManager.AUDIOFOCUS_REQUEST_GRANTED)) return null
    return (deviceRoute(chosen, outputs) as? Route.On)?.output
}

/** Whether a chime under way ends at once: its track left the device asked for, or the phone took the sound. */
fun chimeStops(onTarget: Boolean?, audioMode: Int) =
    routing(true, onTarget, 0) == Routing.FAILED || audioMode != AudioManager.MODE_NORMAL

/** When [frame] was or will be presented, from a track timestamp ([framePosition] at [nanoTime]). */
fun presentedAt(frame: Long, framePosition: Long, nanoTime: Long, rate: Int): Long =
    nanoTime + (frame - framePosition) * 1_000_000_000 / rate
