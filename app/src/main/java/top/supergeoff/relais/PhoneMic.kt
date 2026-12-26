package top.supergeoff.relais

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder

private const val MIC_RATE = 16_000

/** The microphone of the phone. */
class PhoneMic private constructor(private val record: AudioRecord) : Mic {
    override fun read(pcm: ByteArray) = record.read(pcm, 0, pcm.size)

    override fun close() {
        runCatching { record.stop() }
        record.release()
    }

    companion object {
        /** Throws a [SecurityException] without the permission. Null when Android does not give the microphone. */
        fun open(context: Context): Mic? {
            if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                throw SecurityException("RECORD_AUDIO")
            }
            val least = AudioRecord.getMinBufferSize(
                MIC_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
            )
            val record = runCatching {
                AudioRecord(
                    MediaRecorder.AudioSource.VOICE_RECOGNITION, MIC_RATE, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT, maxOf(least, MIC_CHUNK * 4),
                )
            }.getOrNull() ?: return null
            val started = runCatching {
                check(record.state == AudioRecord.STATE_INITIALIZED)
                // Not that of a headset or of a watch.
                context.getSystemService(AudioManager::class.java)
                    .getDevices(AudioManager.GET_DEVICES_INPUTS)
                    .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }
                    ?.let(record::setPreferredDevice)
                record.startRecording()
                check(record.recordingState == AudioRecord.RECORDSTATE_RECORDING)
            }.isSuccess
            if (!started) {
                record.release()
                return null
            }
            return PhoneMic(record)
        }
    }
}
