package dev.carpathian.sdr.core.spectrogram

import dev.carpathian.sdr.core.*
import dev.carpathian.sdr.core.signalid.*
import dev.carpathian.sdr.core.textpaint.PaintHint
import java.io.File
import java.io.RandomAccessFile
import kotlin.math.*

internal object FileChannelNative {
    init {
        System.loadLibrary("sdr_dsp")
    }

    external fun open(rate: Int, offset: Int, width: Int, settings: DoubleArray): Long

    external fun push(
        handle: Long,
        bytes: ByteArray,
        count: Int,
        stride: Int,
        output: FloatArray,
    ): Int

    external fun close(handle: Long)
}

data class FileSection(
    val start: Long,
    val end: Long,
    val listeningHz: Long,
    val spanHz: Int,
    val boundary: String?,
    val sourceStart: Long,
)

/**
 * Random access by file frame. Segment selection prevents transforms from straddling a gap or
 * retune.
 */
class FileSpectrogram
private constructor(
    private val file: File,
    val rate: Int,
    val sections: List<FileSection>,
    val hint: PaintHint?,
    private val format: SampleFormat?,
    private val dataOffset: Long,
    private val offsetHz: Int,
) {
    val pcm
        get() = format == null

    fun bounds(section: FileSection) =
        SignalTimeRange(section.start * 1000.0 / rate, section.end * 1000.0 / rate)

    fun read(
        index: Int,
        range: SignalTimeRange,
        view: SpectrogramView,
        widthHz: Int,
        checkActive: () -> Unit = {},
    ): BurstSpectrogram? {
        val section = sections[index]
        require(range.widthMs > 0 && range.widthMs <= 2500.000001)
        val first = max(section.start, ceil(range.startMs * rate / 1000 - 1e-8).toLong())
        val end = min(section.end, ceil(range.endMs * rate / 1000 - 1e-8).toLong())
        if (first >= end) return null
        if (pcm)
            return WavPcmReader(file).use { reader ->
                reader.seekFrame(first)
                val samples = DoubleArray((end - first).toInt())
                val block = FloatArray(2048)
                var at = 0
                while (at < samples.size) {
                    checkActive()
                    val n = reader.read(block, min(block.size, samples.size - at))
                    check(n > 0) { "WAV ended during inspection." }
                    for (i in 0 until n) samples[at + i] = block[i].toDouble()
                    at += n
                }
                audioSpectrum(samples, rate, first * 1000.0 / rate)
            }
        require(
            rate in ProcessingRates.AUDIO..ProcessingRates.MAX_INPUT &&
                ProcessingRates.converts(
                    rate / ProcessingRates.fskStride(rate),
                    ProcessingRates.AUDIO,
                    161,
                )
        ) {
            "This recorded rate cannot supply the 64 kS/s analysis channel."
        }
        val width = min(widthHz, section.spanHz - 2 * abs(offsetHz))
        require(width >= 2500) {
            "The recorded listening frequency is too close to the passband edge."
        }
        val settings = DoubleArray(3)
        val handle = FileChannelNative.open(rate, offsetHz, width, settings)
        try {
            val delay = settings[0]
            val pad = ceil(delay * 2 + rate / 1000.0).toLong()
            val start = max(section.start, first - pad)
            val stop = min(section.end, end + pad)
            val origin = start * 1000.0 / rate
            val meter =
                SignalFeatureMeter(
                    delay * 1000 / rate,
                    width / 2.0,
                    true,
                    SignalNoiseModel(settings[1], settings[2]),
                )
            val stride = checkNotNull(format).bytesPerComplex
            val bytes = ByteArray(1024 * stride)
            val iq = FloatArray(4100)
            RandomAccessFile(file, "r").use { input ->
                input.seek(dataOffset + start * stride)
                var frame = start
                while (frame < stop) {
                    checkActive()
                    val n = min(1024L, stop - frame).toInt()
                    input.readFully(bytes, 0, n * stride)
                    meter.push(iq, FileChannelNative.push(handle, bytes, n, stride, iq))
                    frame += n
                }
            }
            checkActive()
            val local = SignalTimeRange(range.startMs - origin, range.endMs - origin)
            val result = meter.finish().analysisIq?.spectrogram(local, view) ?: return null
            return result.copy(
                centersMs = DoubleArray(result.centersMs.size) { origin + result.centersMs[it] }
            )
        } finally {
            FileChannelNative.close(handle)
        }
    }

    companion object {
        fun open(file: File): FileSpectrogram {
            if (file.extension == "wav") {
                val w = WavFile.inspect(file)
                return FileSpectrogram(
                    file,
                    w.sampleRate,
                    listOf(FileSection(0, w.frames, w.receivedText?.hz ?: 0, 0, null, 0)),
                    w.paintHint ?: w.receivedText?.view(w.sampleRate, w.frames),
                    null,
                    w.dataOffset,
                    0,
                )
            }
            if (file.extension == "asdriq") {
                val r = ReferenceIq.inspect(file)
                return FileSpectrogram(
                    file,
                    r.config.sampleRate,
                    listOf(
                        FileSection(
                            0,
                            r.samples,
                            r.config.frequencyHz + r.offsetHz,
                            r.config.sampleRate,
                            null,
                            0,
                        )
                    ),
                    null,
                    SampleFormat.CU8,
                    r.headerBytes,
                    r.offsetHz,
                )
            }
            val archive = SigMfArchive.inspect(file)
            val r = archive.recording
            val sections =
                r.segments.mapIndexed { i, s ->
                    val previous = r.segments.getOrNull(i - 1)
                    val gap =
                        previous?.let {
                            s.globalIndex - (it.globalIndex + (s.sampleStart - it.sampleStart))
                        } ?: 0L
                    val boundary =
                        listOfNotNull(
                                s.gapReason,
                                if (gap > 0) "$gap missing source samples" else null,
                                if (previous != null && s.centerHz != previous.centerHz)
                                    "Recorded RF center changed"
                                else null,
                            )
                            .joinToString(" · ")
                            .ifEmpty { null }
                    FileSection(
                        s.sampleStart,
                        r.segments.getOrNull(i + 1)?.sampleStart ?: r.samples,
                        s.centerHz + r.offsetHz,
                        s.usableBandwidthHz ?: r.sampleRate,
                        boundary,
                        s.globalIndex,
                    )
                }
            return FileSpectrogram(
                file,
                r.sampleRate,
                sections,
                r.paintHint,
                r.format,
                archive.dataStart,
                r.offsetHz,
            )
        }
    }
}
