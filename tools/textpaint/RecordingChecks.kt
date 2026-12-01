package dev.carpathian.sdr.tools.textpaint

import dev.carpathian.sdr.core.*
import dev.carpathian.sdr.core.signalid.*
import dev.carpathian.sdr.core.spectrogram.FileSpectrogram
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.*

internal fun checkRecordings(dir: File) {
    fun peak(plot: BurstSpectrogram): Double {
        val row = plot.centersMs.size / 2
        val bin = (0 until plot.bins).maxBy { plot.relativeDb[row * plot.bins + it] }
        return plot.firstHz + bin * plot.stepHz
    }
    for (rate in listOf(8000, 44100, 96000)) {
        val file = File(dir, "unrelated-$rate.wav")
        PcmWavWriter(file, rate).use { out ->
            while (out.frames < rate) {
                val count = min(2048L, rate - out.frames).toInt()
                out.write(
                    FloatArray(count) { sin(2 * PI * 1250 * (it + out.frames) / rate).toFloat() },
                    count,
                )
            }
            out.finish()
        }
        val f = FileSpectrogram.open(file)
        check(f.hint == null)
        val s =
            checkNotNull(f.read(0, SignalTimeRange(725.0, 1000.0), SpectrogramView.AM_AUDIO, 20000))
        check(
            abs(peak(s) - 1250) < s.stepHz && s.centersMs.first() > 725 && s.centersMs.last() < 1000
        )
    }
    val rate = 1024000
    val offset = 35000
    val count = rate / 10
    for (format in SampleFormat.entries) {
        val hz = 145500000L
        val file = File(dir, "ordinary-${format.name}.sigmf")
        file.outputStream().buffered().use { out ->
            SigMfArchive.write(
                out,
                2L * count,
                format,
                rate,
                "fixture",
                "test",
                ReceiverSettings(mode = DemodMode.NFM),
                offset,
            ) { writer ->
                for (seg in 0..1) {
                    val buf =
                        ByteBuffer.allocate(count * format.bytesPerComplex)
                            .order(ByteOrder.LITTLE_ENDIAN)
                    for (k in 0 until count) {
                        val angle = 2 * PI * (offset + if (seg == 0) 2500 else -1500) * k / rate
                        for (x in listOf(cos(angle) * .5, sin(angle) * .5)) when (format) {
                            SampleFormat.CU8 -> buf.put((x * 127.5 + 127.5).roundToInt().toByte())
                            SampleFormat.CS16_LE -> buf.putShort((x * 32768).roundToInt().toShort())
                            SampleFormat.CF32_LE -> buf.putFloat(x.toFloat())
                        }
                    }
                    writer.write(
                        BorrowedIqBlock(
                            buf.array(),
                            buf.capacity(),
                            format,
                            seg * (count + 5000L),
                            if (seg == 0) null else "test gap",
                        ),
                        hz + seg * 100000,
                    )
                }
            }
        }
        val f = FileSpectrogram.open(file)
        check(
            f.sections.size == 2 && f.hint == null && f.sections.last().sourceStart == count + 5000L
        )
        for (seg in 0..1) {
            val section = f.sections[seg]
            check(section.listeningHz == hz + seg * 100000 + offset)
            val s =
                checkNotNull(f.read(seg, SignalTimeRange(80.0, 143.0), SpectrogramView.RF, 16000))
            check(
                s.centersMs.all {
                    it >= max(80.0, seg * 100.0) && it < min(143.0, (seg + 1) * 100.0)
                }
            )
            check(abs(peak(s) - (if (seg == 0) 2500 else -1500)) < 1)
        }
        check(f.read(1, SignalTimeRange(201.0, 220.0), SpectrogramView.RF, 16000) == null)
    }
    println(
        "PASS unrelated 8/44.1/96 kHz WAV and CU8/CS16/CF32 SigMF; original clocks, saved offset, segment retune/loss and EOF"
    )
}
