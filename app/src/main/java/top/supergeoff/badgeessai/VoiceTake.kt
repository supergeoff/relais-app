package top.supergeoff.badgeessai

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack

/** The last voice take, in RAM only. A lost block stays silent. */
object VoiceTake {
    private const val MAX_BLOCKS = 3000 // 60 seconds
    private val blocks = sortedMapOf<Int, ShortArray>()
    private var owner: Any? = null
    private var track: AudioTrack? = null

    @get:Synchronized
    val seconds get() = if (blocks.isEmpty()) 0 else (blocks.lastKey() + 1) / 50

    @get:Synchronized
    val isEmpty get() = blocks.isEmpty()

    @Synchronized
    fun put(session: Any, block: VoiceBlock) {
        if (block.seq >= MAX_BLOCKS) return
        if (owner !== session) {
            owner = session
            blocks.clear()
        }
        blocks[block.seq] = Adpcm(block.predictor, block.index).decode(block.data)
    }

    @Synchronized
    fun play() {
        if (blocks.isEmpty()) return
        val pcm = ShortArray((blocks.lastKey() + 1) * Adpcm.BLOCK_SAMPLES)
        for ((seq, block) in blocks) block.copyInto(pcm, seq * Adpcm.BLOCK_SAMPLES)
        track?.release()
        track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build(),
            )
            .setAudioFormat(
                AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(16000)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build(),
            )
            .setTransferMode(AudioTrack.MODE_STATIC)
            .setBufferSizeInBytes(pcm.size * 2)
            .build()
            .apply {
                write(pcm, 0, pcm.size)
                play()
            }
    }
}
