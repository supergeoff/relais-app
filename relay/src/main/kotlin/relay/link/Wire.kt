package relay.link

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.CharacterCodingException
import java.util.UUID

/** Version 1 of the badge's Bluetooth format. Mirrors model/src/badge/wire.rs. */
object Wire {
    const val VERSION = 1
    const val MAX_MESSAGE = 32 * 1024

    /** The name the badge advertises, with [SERVICE]. */
    const val NAME = "RELAIS"
    val SERVICE: UUID = UUID.fromString("6f1d0001-5b0e-4c55-9d0a-3f2b7c1e8a40")

    /** Notified by the badge: [VoiceFrame]. */
    val VOICE: UUID = UUID.fromString("6f1d0002-5b0e-4c55-9d0a-3f2b7c1e8a40")

    /** Notified by the badge: fragments of JSON messages. */
    val TO_PHONE: UUID = UUID.fromString("6f1d0003-5b0e-4c55-9d0a-3f2b7c1e8a40")

    /** Written with response by the phone: fragments of JSON messages. */
    val TO_BADGE: UUID = UUID.fromString("6f1d0004-5b0e-4c55-9d0a-3f2b7c1e8a40")

    /** Written without response by the phone: the voice of the answer, [speakerFrame] and [speakerStop]. */
    val SPEAKER: UUID = UUID.fromString("6f1d0005-5b0e-4c55-9d0a-3f2b7c1e8a40")
}

private const val FIRST = 0x80
private const val LAST = 0x40
private const val NUMBER = 0x3F

/** The header byte and the 3 bytes of the ATT notification or write. */
private const val OVERHEAD = 4

/** Cuts [message] for a link of this [mtu]. The cut is on bytes, possibly inside a character. */
fun fragments(message: String, mtu: Int): List<ByteArray> {
    val bytes = message.encodeToByteArray()
    val room = (mtu - OVERHEAD).coerceAtLeast(1)
    val count = (bytes.size + room - 1) / room
    return List(count) { n ->
        var header = n and NUMBER
        if (n == 0) header = header or FIRST
        if (n == count - 1) header = header or LAST
        byteArrayOf(header.toByte()) + bytes.copyOfRange(n * room, minOf(bytes.size, (n + 1) * room))
    }
}

/** Puts fragments back together. A broken sequence drops the message under way, nothing else. */
class Reassembly {
    private val message = ByteArrayOutputStream()

    /** The number of the next fragment, null when no message is under way. */
    private var next: Int? = null

    /** The message that this fragment completes. */
    fun add(fragment: ByteArray): String? {
        if (fragment.size < 2) return drop()
        val header = fragment[0].toInt() and 0xFF
        val number = header and NUMBER
        if (header and FIRST != 0) {
            message.reset()
            next = number
        }
        if (number != next || message.size() + fragment.size - 1 > Wire.MAX_MESSAGE) return drop()
        message.write(fragment, 1, fragment.size - 1)
        next = (number + 1) and NUMBER
        if (header and LAST == 0) return null
        val bytes = message.toByteArray()
        reset()
        return try {
            bytes.decodeToString(throwOnInvalidSequence = true)
        } catch (_: CharacterCodingException) {
            null
        }
    }

    fun reset() {
        message.reset()
        next = null
    }

    private fun drop(): String? {
        reset()
        return null
    }
}

private const val HEADER_BYTES = 9
private const val FRAME_BYTES = HEADER_BYTES + Adpcm.BLOCK_BYTES

private fun header(size: Int, stream: Int, seq: Int, predictor: Int, index: Int) =
    ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)
        .putInt(stream).putShort(seq.toShort()).putShort(predictor.toShort()).put(index.toByte())

/**
 * 20 ms of the answer's voice at 16 kHz, laid out as a [VoiceFrame] with [stream] for the take. [codec]
 * goes on: the frame carries the state from before its block.
 */
fun speakerFrame(stream: Int, seq: Int, codec: Adpcm, pcm: ShortArray): ByteArray {
    val frame = header(FRAME_BYTES, stream, seq, codec.predictor, codec.index)
    return frame.put(codec.encode(pcm)).array()
}

/** A frame without sound, which stops the voice of [stream]. */
fun speakerStop(stream: Int, seq: Int): ByteArray = header(HEADER_BYTES, stream, seq, 0, 0).array()

/** 20 ms of the badge's microphone, with the codec state from before the block. */
class VoiceFrame(val turn: Int, val seq: Int, val predictor: Int, val index: Int, val data: ByteArray) {
    companion object {
        fun parse(b: ByteArray): VoiceFrame? {
            if (b.size != FRAME_BYTES) return null
            val header = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN)
            val turn = header.int
            val seq = header.short.toInt() and 0xFFFF
            val predictor = header.short.toInt()
            val index = header.get().toInt() and 0xFF
            if (index > Adpcm.MAX_INDEX) return null
            return VoiceFrame(turn, seq, predictor, index, b.copyOfRange(HEADER_BYTES, b.size))
        }
    }
}

/** At most one second of silence replaces lost frames. */
private const val MAX_LOST = 50

/**
 * Turns the frames of the takes into PCM. Frames are given in the order received, by one decoder per link.
 * Frames lost at the start of a take are not filled: the first one seen starts it.
 */
class VoiceDecoder {
    private var turn: Int? = null
    private var next = 0

    /** PCM 16 kHz, silence before it for lost frames. */
    fun decode(frame: VoiceFrame): ByteArray {
        val gap = (frame.seq - next) and 0xFFFF
        // Half the range and more is a frame from behind, not a loss.
        val lost = if (frame.turn == turn && gap < 0x8000) minOf(gap, MAX_LOST) else 0
        turn = frame.turn
        next = (frame.seq + 1) and 0xFFFF
        val silence = lost * Adpcm.BLOCK_SAMPLES * 2
        val pcm = ByteBuffer.allocate(silence + Adpcm.BLOCK_SAMPLES * 2).order(ByteOrder.LITTLE_ENDIAN)
        pcm.position(silence)
        Adpcm(frame.predictor, frame.index).decode(frame.data).forEach { pcm.putShort(it) }
        return pcm.array()
    }
}
