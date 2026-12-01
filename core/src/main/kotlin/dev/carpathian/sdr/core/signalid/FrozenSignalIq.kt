package dev.carpathian.sdr.core.signalid

import dev.carpathian.sdr.core.spectrogram.audioSpectrum
import dev.carpathian.sdr.core.spectrogram.fft
import kotlin.math.*

data class FrequencyHistogram(val firstHz: Double, val stepHz: Double, val counts: IntArray) {
    /** Width of the central 80% of the measured frequency distribution, including bin width. */
    fun centralWidthHz(): Double {
        val total = counts.sum()
        if (total <= 0) return Double.POSITIVE_INFINITY
        var cumulative = 0
        val lo =
            counts.indexOfFirst {
                cumulative += it
                cumulative > total * .1
            }
        cumulative = 0
        val hi =
            counts.indexOfFirst {
                cumulative += it
                cumulative >= total * .9
            }
        return (hi - lo + 1) * stepHz
    }
}

enum class SpectrogramView {
    RF,
    FM_AUDIO,
    AM_AUDIO,
}

/**
 * A presentation heuristic, not a modulation classification. Explicit overrides take precedence.
 */
fun defaultSpectrogramView(detail: FrozenSignalDetail, fskLike: Boolean): SpectrogramView {
    if (fskLike) return SpectrogramView.RF
    val variation = detail.amplitudeVariation ?: return SpectrogramView.RF
    return when {
        variation < .10 -> SpectrogramView.FM_AUDIO
        variation >= .25 &&
            (detail.histogram?.centralWidthHz() ?: Double.POSITIVE_INFINITY) < 500 ->
            SpectrogramView.AM_AUDIO
        else -> SpectrogramView.RF
    }
}

typealias BurstSpectrogram = dev.carpathian.sdr.core.spectrogram.BurstSpectrogram

data class FrozenSignalDetail(
    val frequency: SignalPlot?,
    val histogram: FrequencyHistogram?,
    val spectrogram: BurstSpectrogram?,
    val amplitudeVariation: Double?,
)

/**
 * Owned, bounded snapshot of the existing 64 kS/s narrow analysis channel. Never retain native pool
 * slots or source-rate IQ. Only the final contiguous segment is inspected, with its original
 * filter-delay correction. These measurements are descriptive, never protocol proofs.
 */
class FrozenSignalIq
internal constructor(
    samples: FloatArray,
    private val count: Int,
    private val startMs: Double,
    private val edgeHz: Double,
    noisePower: Double,
) {
    private val iq = samples.copyOf(count * 2)
    private val threshold = max(1e-13, noisePower * 3.0)

    fun inspect(range: SignalTimeRange, includeSpectrogram: Boolean = true): FrozenSignalDetail {
        val first = ceil((range.startMs - startMs) * 64 - 1e-9).toInt().coerceAtLeast(0)
        val last = floor((range.endMs - startMs) * 64 + 1e-9).toInt().coerceAtMost(count - 1)
        if (first > last) return FrozenSignalDetail(null, null, null, null)
        val length = last - first + 1
        val frequency = FloatArray(length) { Float.NaN }
        val counts = IntArray(64)
        val half = edgeHz.coerceIn(1.0, 32000.0)
        val step = 2 * half / counts.size
        var total = 0.0
        var squares = 0.0
        var active = 0
        var valid = 0
        var previousPower = 0.0
        // Average conjugate products, not wrapped phase angles. Reset at each masked
        // sample so smoothing cannot manufacture a frequency across a quiet interval.
        val diffI = DoubleArray(5)
        val diffQ = DoubleArray(5)
        var sumI = 0.0
        var sumQ = 0.0
        var head = 0
        var filled = 0
        for (index in first..last) {
            val i = iq[2 * index].toDouble()
            val q = iq[2 * index + 1].toDouble()
            val power = i * i + q * q
            if (power >= threshold) {
                total += sqrt(power)
                squares += power
                active++
            }
            if (index > first && power >= threshold && previousPower >= threshold) {
                val pi = iq[2 * index - 2].toDouble()
                val pq = iq[2 * index - 1].toDouble()
                val re = i * pi + q * pq
                val im = q * pi - i * pq
                if (filled == diffI.size) {
                    sumI -= diffI[head]
                    sumQ -= diffQ[head]
                } else filled++
                diffI[head] = re
                diffQ[head] = im
                sumI += re
                sumQ += im
                head = (head + 1) % diffI.size
                if (filled == diffI.size && (sumI != 0.0 || sumQ != 0.0)) {
                    val hz = atan2(sumQ, sumI) * 64000 / (2 * PI)
                    // The five consecutive phase differences are centered 2.5 samples
                    // before the newest sample. The plot origin carries the half sample.
                    frequency[index - first - 2] = (hz / 1000).toFloat()
                    if (abs(hz) <= half) counts[((hz + half) / step).toInt().coerceIn(0, 63)]++
                    valid++
                }
            } else {
                sumI = 0.0
                sumQ = 0.0
                head = 0
                filled = 0
            }
            previousPower = power
        }
        // Don't classify a mixed burst/noise selection by statistics on the surviving subset.
        val variation =
            if (active >= 32 && active >= length * .9 && total > 0) {
                val mean = total / active
                sqrt(max(0.0, squares / active - mean * mean)) / mean
            } else null
        val frequencyPlot =
            if (valid > 0)
                SignalPlot(startMs + (first - .5) / 64.0, 1.0 / 64, frequency, "kHz")
                    .envelopeDetail(range, 1024)
                    ?.takeIf { plot -> plot.values.any { it.isFinite() } }
            else null
        return FrozenSignalDetail(
            frequencyPlot,
            if (counts.sum() > 0) FrequencyHistogram(-half, step, counts) else null,
            if (includeSpectrogram) spectrogram(first, last, half) else null,
            variation,
        )
    }

    /** Inspect only the requested view, on the same frozen time axis as the frequency trace. */
    fun spectrogram(range: SignalTimeRange, view: SpectrogramView): BurstSpectrogram? {
        val first = ceil((range.startMs - startMs) * 64 - 1e-9).toInt().coerceAtLeast(0)
        val last = floor((range.endMs - startMs) * 64 + 1e-9).toInt().coerceAtMost(count - 1)
        if (first > last) return null
        return when (view) {
            SpectrogramView.RF -> spectrogram(first, last, edgeHz.coerceIn(1.0, 32000.0))
            else -> audioSpectrogram(first, last, view)
        }
    }

    private fun audioSpectrogram(first: Int, last: Int, view: SpectrogramView): BurstSpectrogram? {
        val fm = view == SpectrogramView.FM_AUDIO
        // A phase difference belongs halfway between its two IQ samples. Never use
        // a sample outside the selection, even for the first discriminator output.
        val begin = first + if (fm) 1 else 0
        val length = last - begin + 1
        if (length < 1024) return null
        val audio = DoubleArray(length)
        val valid = BooleanArray(length)
        for (j in audio.indices) {
            val index = begin + j
            val i = iq[2 * index].toDouble()
            val q = iq[2 * index + 1].toDouble()
            val power = i * i + q * q
            if (fm) {
                val pi = iq[2 * index - 2].toDouble()
                val pq = iq[2 * index - 1].toDouble()
                if (power >= threshold && pi * pi + pq * pq >= threshold) {
                    audio[j] = atan2(q * pi - i * pq, i * pi + q * pq) * 64000 / (2 * PI)
                    valid[j] = true
                }
            } else {
                audio[j] = sqrt(power)
                valid[j] = true
            }
        }
        val origin = startMs + (begin - if (fm) .5 else 0.0) / 64
        return audioSpectrum(audio, 64000, origin, valid)
    }

    private fun spectrogram(first: Int, last: Int, half: Double): BurstSpectrogram? {
        val count = last - first + 1
        if (count < 32) return null
        val n = minOf(128, Integer.highestOneBit(count))
        val stepHz = 64000.0 / n
        val limit = minOf(n / 2 - 1, ceil(half / stepHz).toInt())
        val bins = 2 * limit + 1
        val travel = count - n
        val rows = minOf(160, 1 + ceil(travel / (n / 2.0)).toInt())
        val centers = DoubleArray(rows)
        val data = FloatArray(rows * bins)
        val window = DoubleArray(n) { .5 - .5 * cos(2 * PI * it / (n - 1)) }
        val re = DoubleArray(n)
        val im = DoubleArray(n)
        var peak = 0.0
        for (row in 0 until rows) {
            val from =
                first + if (rows == 1) 0 else (row * travel.toDouble() / (rows - 1)).roundToInt()
            centers[row] = startMs + (from + (n - 1) / 2.0) / 64
            for (j in 0 until n) {
                re[j] = iq[2 * (from + j)] * window[j]
                im[j] = iq[2 * (from + j) + 1] * window[j]
            }
            fft(re, im)
            for (bin in -limit..limit) {
                val k = (bin + n) % n
                val p = re[k] * re[k] + im[k] * im[k]
                data[row * bins + bin + limit] = p.toFloat()
                peak = max(peak, p)
            }
        }
        for (i in data.indices) data[i] =
            (10 * log10(max(1e-8, data[i] / max(peak, 1e-30)))).toFloat()
        return BurstSpectrogram(centers, n / 64.0, -limit * stepHz, stepHz, bins, data)
    }
}
