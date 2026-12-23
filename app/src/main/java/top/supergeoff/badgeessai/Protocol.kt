package top.supergeoff.badgeessai

// Wire formats shared with the badge firmware (model/src/essai.rs). Integers are little-endian.

const val DEVICE_NAME = "badge-essai"
const val SERVICE_UUID = "9a37db1e-2758-4133-a668-4dda4dab2539"
const val VOICE_UUID = "aaaa5cbe-42f7-4478-a04a-3874620c42cb"
const val RECORD_UUID = "21d8c25c-417b-4b69-8471-cd3821f0a726"
const val COMMAND_UUID = "9fdec1dc-9ead-4f28-8e91-ad8997cd964b"

const val KIND_SILENCE = 0
const val KIND_MIC = 1
const val KIND_END = 2

const val CAUSE_TIMER = 0
const val OUTCOME_RUNNING = 255
const val TIME_UNKNOWN = 65535

private fun ByteArray.u8(i: Int) = this[i].toInt() and 255
private fun ByteArray.u16(i: Int) = u8(i) or (u8(i + 1) shl 8)
private fun le16(v: Int) = byteArrayOf(v.toByte(), (v shr 8).toByte())

class VoiceBlock(val seq: Int, val predictor: Int, val index: Int, val kind: Int, val data: ByteArray) {
    companion object {
        const val SIZE = 6 + Adpcm.BLOCK_BYTES

        fun parse(b: ByteArray): VoiceBlock? =
            if (b.size != SIZE) null
            else VoiceBlock(b.u16(0), b.u16(2).toShort().toInt(), b.u8(4), b.u8(5), b.copyOfRange(6, SIZE))
    }
}

data class WakeRecord(
    val n: Int,
    val cause: Int,
    val outcome: Int,
    /** Badge RTC clock, in seconds. */
    val atS: Long,
    val advMs: Int,
    val connectedMs: Int,
    val encryptedMs: Int,
    val subscribedMs: Int,
    val firstSentMs: Int,
    val sent: Int,
    val dropped: Int,
    val interval: Int,
    val phy: Int,
    val battery: Int,
    val flags: Int,
    val bootMs: Int,
) {
    companion object {
        const val SIZE = 28

        fun parse(b: ByteArray): WakeRecord? = if (b.size != SIZE) null else WakeRecord(
            n = b.u16(0),
            cause = b.u8(2),
            outcome = b.u8(3),
            atS = b.u16(4).toLong() or (b.u16(6).toLong() shl 16),
            advMs = b.u16(8),
            connectedMs = b.u16(10),
            encryptedMs = b.u16(12),
            subscribedMs = b.u16(14),
            firstSentMs = b.u16(16),
            sent = b.u16(18),
            dropped = b.u16(20),
            interval = b.u8(22),
            phy = b.u8(23),
            battery = b.u8(24),
            flags = b.u8(25),
            bootMs = b.u16(26),
        )
    }
}

sealed interface Command {
    fun toBytes(): ByteArray

    data class Start(val periodMin: Int, val sessionS: Int, val screen: Boolean, val count: Int) : Command {
        override fun toBytes() =
            byteArrayOf(1) + le16(periodMin) + le16(sessionS) + byteArrayOf(if (screen) 1 else 0) + le16(count)
    }

    data object Stop : Command {
        override fun toBytes() = byteArrayOf(3)
    }

    companion object {
        fun parse(b: ByteArray): Command? = when {
            b.size == 8 && b[0].toInt() == 1 -> Start(b.u16(1), b.u16(3), b[5].toInt() != 0, b.u16(6))
            b.size == 1 && b[0].toInt() == 3 -> Stop
            else -> null
        }
    }
}
