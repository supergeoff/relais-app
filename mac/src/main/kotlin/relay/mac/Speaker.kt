package relay.mac

import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioSystem
import javax.sound.sampled.DataLine
import javax.sound.sampled.SourceDataLine
import kotlinx.coroutines.flow.MutableSharedFlow
import relay.call.Speaker

private const val RATE = 24_000
/** 100 ms of PCM 16 bit mono. */
private const val BUFFER = RATE / 10 * 2
private const val STALLED = 2_000_000_000L
private const val KEPT_OPEN = 1_000_000_000L
private const val LOOK_AGAIN = 2_000_000_000L

/** One opened output, PCM 16 bit mono at 24 kHz. */
interface AudioLine {
    /** Bytes that [write] takes without waiting. */
    val free: Int

    /** Samples played since the opening. */
    val position: Long
    fun write(pcm: ByteArray, offset: Int, length: Int)

    /** Drops what was not played. */
    fun close()
}

private class SystemLine(private val line: SourceDataLine) : AudioLine {
    override val free get() = line.available()
    override val position get() = line.longFramePosition
    override fun write(pcm: ByteArray, offset: Int, length: Int) {
        line.write(pcm, offset, length)
    }
    override fun close() {
        line.flush()
        line.close()
    }
}

/** The default output of the Mac, or null when there is none. */
fun defaultLine(): AudioLine? = try {
    val format = AudioFormat(RATE.toFloat(), 16, 1, true, false)
    val line = AudioSystem.getSourceDataLine(format)
    line.open(format, BUFFER)
    line.start()
    SystemLine(line)
} catch (_: Exception) {
    null
}

/** Whether the Mac has an audio output at all. */
fun hasOutput(): Boolean = runCatching {
    val format = AudioFormat(RATE.toFloat(), 16, 1, true, false)
    AudioSystem.isLineSupported(DataLine.Info(SourceDataLine::class.java, format))
}.getOrDefault(false)

/** Stands for a missing output: it takes the sound at its real pace and plays nothing. */
private class NoLine(private val nanos: () -> Long) : AudioLine {
    private var written = 0L
    private var played = 0L
    private var at = nanos()

    override val position: Long
        get() {
            val now = nanos()
            val elapsed = (now - at) * RATE / 1_000_000_000
            if (played + elapsed >= written) {
                played = written
                at = now
                return played
            }
            return played + elapsed
        }

    override val free get() = BUFFER - ((written - position) * 2).toInt()

    override fun write(pcm: ByteArray, offset: Int, length: Int) {
        // The pace starts again from here after a silence.
        position
        written += length / 2
    }

    override fun close() {}
}

/**
 * The voice on the Mac. Nothing here waits for the sound: [step] moves what fits into the line, and a
 * thread of its own calls it. The count of samples heard comes from the position of the line.
 */
class MacSpeaker(
    private val open: () -> AudioLine?,
    private val nanos: () -> Long = System::nanoTime,
    private val present: () -> Boolean = { true },
) : Speaker, AutoCloseable {
    override val idle = MutableSharedFlow<Unit>(extraBufferCapacity = 64)

    private var lookedAt: Long? = null
    private var found = false

    /** Looked for again from time to time: an output may be plugged or removed. */
    override val available: Boolean
        @Synchronized get() {
            val now = nanos()
            val last = lookedAt
            if (last == null || now - last >= LOOK_AGAIN) {
                lookedAt = now
                found = present()
            }
            return found
        }

    private val lock = Object()
    private val queue = ArrayDeque<ByteArray>()
    private var offset = 0
    private var line: AudioLine? = null
    /** Lines that wait to be closed. */
    private val left = ArrayDeque<AudioLine>()
    private var stuck = false
    private var written = 0L
    private var seen = 0L
    private var movedAt = 0L
    private var drainedAt: Long? = null

    /** Samples heard on the lines closed before, and the highest count ever given. */
    private var before = 0L
    private var given = 0L
    private var closed = false
    private var thread: Thread? = null

    override fun play(pcm24k: ByteArray) = synchronized(lock) {
        if (pcm24k.size >= 2) queue.addLast(pcm24k.copyOf(pcm24k.size and 1.inv()))
        lock.notifyAll()
    }

    override fun stop() = synchronized(lock) {
        queue.clear()
        offset = 0
        stuck = false
        leave(playedSamples() - before)
        lock.notifyAll()
    }

    override fun playedSamples(): Long = synchronized(lock) {
        val here = runCatching { line?.position }.getOrNull()?.coerceIn(0, written) ?: 0
        given = maxOf(given, before + here)
        given
    }

    /** Leaves the line, to be closed by [closeLeft]: [heard] of its samples count. */
    private fun leave(heard: Long) {
        before += heard
        given = maxOf(given, before)
        before = given
        line?.let(left::add)
        line = null
        written = 0
        drainedAt = null
    }

    /** Opening and closing may take long: they are done outside the lock, by the one who steps. */
    private fun closeLeft() {
        while (true) {
            val old = synchronized(lock) { left.removeFirstOrNull() } ?: return
            runCatching { old.close() }
        }
    }

    private fun openWanted() {
        val wanted = synchronized(lock) {
            if (line != null || queue.isEmpty()) return
            stuck
        }
        // After a line that stopped, the voice under way is finished without an output.
        val opened = (if (wanted) null else runCatching(open).getOrNull()) ?: NoLine(nanos)
        synchronized(lock) {
            // A stop may have come meanwhile.
            if (queue.isEmpty()) {
                left.add(opened)
            } else {
                line = opened
                seen = 0
                movedAt = nanos()
            }
        }
    }

    fun step() {
        closeLeft()
        openWanted()
        val drained = synchronized(lock) {
            try {
                move()
            } catch (_: Exception) {
                lose()
            }
        }
        if (drained) idle.tryEmit(Unit)
        closeLeft()
    }

    /** The line is lost. What it held counts as heard: the count still reaches its end. */
    private fun lose(): Boolean {
        val waiting = queue.isNotEmpty()
        leave(written)
        stuck = waiting
        return !waiting
    }

    /** True when the last sample queued has just been played. */
    private fun move(): Boolean {
        val current = line ?: return false
        val now = nanos()
        val position = current.position
        if (position != seen || position >= written) {
            seen = position
            movedAt = now
        } else if (now - movedAt >= STALLED) {
            return lose()
        }
        while (queue.isNotEmpty()) {
            val head = queue.first()
            val length = minOf(head.size - offset, current.free and 1.inv())
            if (length <= 0) break
            current.write(head, offset, length)
            written += length / 2
            offset += length
            drainedAt = null
            if (offset == head.size) {
                queue.removeFirst()
                offset = 0
            }
        }
        if (queue.isNotEmpty() || current.position < written) return false
        val since = drainedAt
        if (since == null) {
            drainedAt = now
            val said = written > 0
            // The next voice tries the output again.
            if (stuck) {
                stuck = false
                leave(written)
            }
            return said
        }
        // Opened again for the next voice: the default output may have changed.
        if (now - since >= KEPT_OPEN) leave(written)
        return false
    }

    fun start() {
        thread = Thread({
            while (!synchronized(lock) { closed }) {
                step()
                synchronized(lock) {
                    // Nothing is missed: what wakes this thread takes the same lock.
                    if (!closed && left.isEmpty()) lock.wait(if (line == null && queue.isEmpty()) 0L else 5L)
                }
            }
            closeLeft()
        }, "speaker").apply {
            isDaemon = true
            start()
        }
    }

    override fun close() {
        synchronized(lock) {
            closed = true
            stop()
        }
        val running = thread
        if (running == null) closeLeft() else running.join(1_000)
    }
}
