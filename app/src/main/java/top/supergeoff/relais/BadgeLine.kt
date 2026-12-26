package top.supergeoff.relais

import relay.call.AudioLine
import relay.call.Downsampler
import relay.call.OUTPUT_RATE
import relay.link.Adpcm
import relay.link.speakerFrame
import relay.link.speakerStop

/** Takes the frames of the voice to the badge. Neither call blocks. */
interface VoiceSink {
    fun say(frame: ByteArray)

    /** The line of [stream] is closed: what waits of it is dropped, then [stop] is sent, if any. */
    fun hush(stream: Int, stop: ByteArray?)
}

/** The badge as an output of the sound: [sink] is there while it can be spoken to. */
class BadgeOutput {
    @Volatile var sink: VoiceSink? = null
        private set

    /** Told each change of [sink], from the thread of the link. */
    @Volatile var listener: () -> Unit = {}

    @Synchronized
    fun attach(voice: VoiceSink) {
        if (sink === voice) return
        sink = voice
        listener()
    }

    @Synchronized
    fun detach(voice: VoiceSink) {
        if (sink !== voice) return
        sink = null
        listener()
    }
}

private const val MS = 1_000_000L
/** How much sound is sent ahead of the clock. */
private const val ADVANCE = 400 * MS
/** The badge is heard this long after the first frame: 200 ms of reserve, within 220 ms of speaker wake-up. */
private const val DELAY = 220 * MS
/** Once dry for this long, the badge gathers its reserve again. */
private const val DRY = 200 * MS
/** With nothing written for this long, the last part of a block is completed with silence and sent. */
private const val FLUSH_AFTER = 100 * MS
/** No more than [PACED] frames within [PACE]: the badge has 32 Bluetooth packets for both directions. */
private const val PACE = 60 * MS
private const val PACED = 8
/** Samples of the voice that make one frame. */
private const val FRAME_SAMPLES = OUTPUT_RATE / 50

private fun samples(nanos: Long) = nanos * OUTPUT_RATE / (1000 * MS)

private fun duration(samples: Long) = samples * 1000 * MS / OUTPUT_RATE

/**
 * One voice said by the badge, as [relay.call.LineSpeaker] sees it. Nothing comes back from the badge:
 * what it played is told by the clock. Every method may be called from any thread, and none blocks.
 */
class BadgeLine(
    private val sink: VoiceSink,
    private val stream: Int,
    private val nanos: () -> Long,
    firstSeq: Int = 0,
) : AudioLine {
    private val down = Downsampler()
    private val codec = Adpcm()
    private val block = ShortArray(Adpcm.BLOCK_SAMPLES)
    private var filled = 0
    private var seq = firstSeq
    private var frames = 0L
    /** When the last frames left, [PACED] at most. */
    private val paced = ArrayDeque<Long>()

    private var written = 0L
    private var writtenAt = 0L
    /** When the badge has played all that was written. */
    private var playedAt = 0L
    private var heard = 0L
    /** Something written may still be held by the filter or the block. */
    private var unflushed = false
    private var dead = false
    private var closed = false

    override val free: Int
        @Synchronized get() {
            check(!dead)
            flushWhenLate()
            val now = nanos()
            val ahead = if (written == 0L) 0 else (playedAt - DELAY - now).coerceAtLeast(0)
            while (paced.isNotEmpty() && now - paced.first() >= PACE) paced.removeFirst()
            // What waits in the block is at 16 kHz: two samples for three of the voice.
            val pace = ((PACED - paced.size) * FRAME_SAMPLES - (filled * 3 + 1) / 2).toLong()
            return (minOf(samples(ADVANCE - ahead), pace).coerceAtLeast(0) * 2).toInt()
        }

    override val position: Long
        @Synchronized get() {
            check(!dead)
            flushWhenLate()
            return played()
        }

    @Synchronized
    override fun write(pcm: ByteArray, offset: Int, length: Int) {
        if (dead || closed || length < 2) return
        val now = nanos()
        playedAt = when {
            written == 0L -> now + DELAY
            // The badge ran dry, and received nothing for long enough to gather its reserve again.
            now >= playedAt && now - writtenAt >= DRY -> now + DELAY
            else -> maxOf(playedAt, now)
        } + duration((length / 2).toLong())
        written += length / 2
        writtenAt = now
        unflushed = true
        send(down.convert(pcm, offset, length))
    }

    /** Silences the line for good: the speaker, which reads it, then leaves it. */
    @Synchronized
    fun kill() {
        dead = true
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        sink.hush(stream, if (frames > 0 && played() < written) speakerStop(stream, seq) else null)
    }

    private fun played(): Long {
        val left = (playedAt - nanos()).coerceAtLeast(0)
        heard = maxOf(heard, (written - samples(left)).coerceIn(0, written))
        return heard
    }

    private fun flushWhenLate() {
        if (!unflushed || closed || nanos() - writtenAt < FLUSH_AFTER) return
        unflushed = false
        send(down.end())
        if (filled > 0) {
            block.fill(0, filled)
            frame()
        }
    }

    private fun send(pcm16k: ShortArray) {
        for (sample in pcm16k) {
            block[filled++] = sample
            if (filled == block.size) frame()
        }
    }

    private fun frame() {
        filled = 0
        frames++
        paced.addLast(nanos())
        while (paced.size > PACED) paced.removeFirst()
        sink.say(speakerFrame(stream, seq, codec, block))
        seq = (seq + 1) and 0xFFFF
    }
}
