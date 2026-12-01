package dev.carpathian.sdr.tools.textpaint

import dev.carpathian.sdr.core.spectrogram.NfmTextDetector
import java.io.File
import java.util.Locale
import kotlin.math.abs

/**
 * .s16 inputs are 8 kHz mono PCM. WAV input can have any rate. ffmpeg feeds the production 64 kHz
 * tap.
 */
fun main(args: Array<String>) {
    for (name in args) {
        val file = File(name)
        var sampleCount = 0L
        var firstTone = -1L
        val hits = mutableListOf<Long>()
        val onset = mutableListOf<Long>()
        val ends = mutableListOf<Long>()
        val detector =
            NfmTextDetector(
                object : NfmTextDetector.Output {
                    var t = 0L

                    override fun sample(value: Float) {
                        t++
                        if (firstTone < 0 && abs(value) > .001f) firstTone = t
                    }

                    override fun start(on: Long, detected: Long) {
                        hits.add(detected)
                        onset.add(on)
                    }

                    override fun end() {
                        ends.add(t)
                    }
                }
            )
        val cmd = mutableListOf("ffmpeg", "-loglevel", "error")
        if (file.extension == "s16") cmd.addAll(listOf("-f", "s16le", "-ar", "8000", "-ac", "1"))
        cmd.addAll(
            listOf("-i", file.absolutePath, "-ar", "64000", "-ac", "1", "-f", "f32le", "pipe:1")
        )
        val proc = ProcessBuilder(cmd).redirectError(ProcessBuilder.Redirect.INHERIT).start()
        val buffer = ByteArray(4096)
        val floats = FloatArray(1024)
        proc.inputStream.buffered().use { stream ->
            while (true) {
                val n = stream.readNBytes(buffer, 0, buffer.size)
                if (n == 0) break
                for (i in 0 until n / 4) {
                    val j = i * 4
                    floats[i] =
                        Float.fromBits(
                            (buffer[j].toInt() and 255) or
                                ((buffer[j + 1].toInt() and 255) shl 8) or
                                ((buffer[j + 2].toInt() and 255) shl 16) or
                                (buffer[j + 3].toInt() shl 24)
                        )
                }
                detector.push64k(floats, n / 4)
                sampleCount += n / 4
            }
        }
        check(proc.waitFor() == 0)
        val delay = hits.firstOrNull()?.let { (it - firstTone) / 8000.0 } ?: Double.NaN
        println(
            "%s\t%.3f\t%d\t%.3f\t%s\t%s\t%s"
                .format(
                    Locale.US,
                    file.name,
                    sampleCount / 64000.0,
                    hits.size,
                    delay,
                    hits,
                    onset,
                    ends,
                )
        )
    }
}
