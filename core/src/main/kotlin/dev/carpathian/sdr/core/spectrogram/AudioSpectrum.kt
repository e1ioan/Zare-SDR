package dev.carpathian.sdr.core.spectrogram

import kotlin.math.*

/** Rows are actual FFT window centers, not a continuous interpolated waterfall. */
data class BurstSpectrogram(
    val centersMs: DoubleArray,
    val windowMs: Double,
    val firstHz: Double,
    val stepHz: Double,
    val bins: Int,
    val relativeDb: FloatArray,
)

/** A 16 ms Hann window on the input clock, zero-padded only for the radix-two FFT. */
fun audioSpectrum(
    audio: DoubleArray,
    rate: Int,
    originMs: Double,
    valid: BooleanArray? = null,
): BurstSpectrogram? {
    require(rate in 8000..96000 && (valid == null || audio.size == valid.size))
    val n = (rate * .016).roundToInt()
    if (audio.size < n) return null
    val fftSize = Integer.highestOneBit(n - 1) * 2
    val stepHz = rate.toDouble() / fftSize
    val bins = (3200 / stepHz).toInt() + 1
    val travel = audio.size - n
    val rows = minOf(320, 1 + ceil(travel / (n / 2.0)).toInt())
    val centers = DoubleArray(rows)
    val data = FloatArray(rows * bins)
    val window = DoubleArray(n) { .5 - .5 * cos(2 * PI * it / (n - 1)) }
    val re = DoubleArray(fftSize)
    val im = DoubleArray(fftSize)
    var peak = 0.0
    for (row in 0 until rows) {
        val from = if (rows == 1) 0 else (row * travel.toDouble() / (rows - 1)).roundToInt()
        centers[row] = originMs + (from + (n - 1) / 2.0) * 1000 / rate
        // Remove DC locally, using only valid discriminator samples. Masked
        // samples remain silent rather than becoming steps of minus the mean.
        var sum = 0.0
        var active = 0
        for (j in 0 until n) {
            if (valid == null || valid[from + j]) {
                sum += audio[from + j]
                active++
            }
        }
        val mean = if (active > 0) sum / active else 0.0
        for (j in 0 until n) {
            re[j] =
                if (valid == null || valid[from + j]) (audio[from + j] - mean) * window[j] else 0.0
            im[j] = 0.0
        }
        re.fill(0.0, n)
        im.fill(0.0, n)
        fft(re, im)
        for (bin in 0 until bins) {
            val p = re[bin] * re[bin] + im[bin] * im[bin]
            data[row * bins + bin] = p.toFloat()
            peak = max(peak, p)
        }
    }
    for (i in data.indices) data[i] = (10 * log10(max(1e-8, data[i] / max(peak, 1e-30)))).toFloat()
    return BurstSpectrogram(centers, n * 1000.0 / rate, 0.0, stepHz, bins, data)
}

// Small in-place radix-2 FFT. Arrays are private scratch for a single frozen inspection.
internal fun fft(re: DoubleArray, im: DoubleArray) {
    val n = re.size
    var j = 0
    for (i in 1 until n) {
        var bit = n / 2
        while ((j and bit) != 0) {
            j = j xor bit
            bit /= 2
        }
        j = j xor bit
        if (i < j) {
            val r = re[i]
            val q = im[i]
            re[i] = re[j]
            im[i] = im[j]
            re[j] = r
            im[j] = q
        }
    }
    var length = 2
    while (length <= n) {
        for (k in 0 until length / 2) {
            val a = -2 * PI * k / length
            val c = cos(a)
            val s = sin(a)
            for (i in k until n step length) {
                val b = i + length / 2
                val r = re[b] * c - im[b] * s
                val q = re[b] * s + im[b] * c
                re[b] = re[i] - r
                im[b] = im[i] - q
                re[i] += r
                im[i] += q
            }
        }
        length *= 2
    }
}
