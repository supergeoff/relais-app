package relay.mac

import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioSystem
import javax.sound.sampled.DataLine
import javax.sound.sampled.SourceDataLine
import relay.call.AudioLine
import relay.call.OUTPUT_BUFFER
import relay.call.OUTPUT_RATE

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
    val format = AudioFormat(OUTPUT_RATE.toFloat(), 16, 1, true, false)
    val line = AudioSystem.getSourceDataLine(format)
    line.open(format, OUTPUT_BUFFER)
    line.start()
    SystemLine(line)
} catch (_: Exception) {
    null
}

/** Whether the Mac has an audio output at all. */
fun hasOutput(): Boolean = runCatching {
    val format = AudioFormat(OUTPUT_RATE.toFloat(), 16, 1, true, false)
    AudioSystem.isLineSupported(DataLine.Info(SourceDataLine::class.java, format))
}.getOrDefault(false)
