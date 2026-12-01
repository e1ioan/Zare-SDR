package dev.carpathian.sdr.core

import kotlin.math.*

data class DisplayLevels(
    val floorDb: Float = -103f,
    val rangeDb: Float = 45f,
    val noiseDb: Float = Float.NaN,
) {
    val topDb
        get() = floorDb + rangeDb
}

/** One slow global scale, never a different normalization for each stored row. */
class AutoDisplayLevels {
    private var noise = Double.NaN
    private var time = Long.MIN_VALUE
    private var center = Long.MIN_VALUE

    fun reset() {
        noise = Double.NaN
        time = Long.MIN_VALUE
    }

    fun process(bins: FloatArray, ns: Long, centerHz: Long): DisplayLevels {
        val finite = bins.filter { it.isFinite() }.sorted()
        if (finite.isEmpty()) return DisplayLevels(noiseDb = Float.NaN)
        val n = finite.size
        val median =
            if (n % 2 == 0) (finite[n / 2 - 1].toDouble() + finite[n / 2]) / 2
            else finite[n / 2].toDouble()
        val dt = ns - time
        if (!noise.isFinite() || center != centerHz || dt <= 0 || dt > 500_000_000L) noise = median
        else {
            val change = (median - noise) * (1 - exp(-dt / 3_000_000_000.0))
            // Slow global tracking, at most 1 dB/s; no frame-to-frame pumping.
            noise += change.coerceIn(-dt / 1e9, dt / 1e9)
        }
        time = ns
        center = centerHz
        return DisplayLevels((round((noise - 3) * 2) / 2).toFloat(), 45f, noise.toFloat())
    }
}

data class RfSignal(val powerDbfs: Float = Float.NaN, val snrDb: Float = Float.NaN)

object RfSignalEstimate {
    /**
     * Approximate rectangular channel integral. Hann ENBW≈1.5 bins; noise mean uses an explicit
     * median/mean ratio (ln(2) for one FFT). No calibrated dBm claim.
     */
    fun measure(
        bins: FloatArray,
        rate: Int,
        offset: Int,
        receiver: ReceiverSettings,
        noiseDb: Float,
        noiseMedianRatio: Double = ln(2.0),
    ): RfSignal {
        if (
            !noiseDb.isFinite() ||
                bins.isEmpty() ||
                !noiseMedianRatio.isFinite() ||
                noiseMedianRatio <= 0
        )
            return RfSignal()
        val width = receiver.bandwidthHz.toDouble()
        val low =
            offset +
                when (receiver.mode) {
                    DemodMode.USB -> 0.0
                    DemodMode.LSB -> -width
                    else -> -width / 2
                }
        val high = low + width
        var sum = 0.0
        var count = 0
        bins.forEachIndexed { i, db ->
            val hz = (i.toDouble() / bins.size - .5) * rate
            if (hz >= low && hz <= high && db.isFinite()) {
                sum += 10.0.pow(db / 10.0)
                count++
            }
        }
        if (count == 0 || sum <= 0) return RfSignal()
        val total = sum / 1.5
        val noise = 10.0.pow(noiseDb / 10.0) / noiseMedianRatio * count / 1.5
        val snr = if (total > noise) (10 * log10((total - noise) / noise)).toFloat() else Float.NaN
        return RfSignal((10 * log10(total)).toFloat(), snr)
    }
}

object TuningGrid {
    /** The starting channel supplies the grid offset, e.g. 98.1 MHz on a 200 kHz FM grid. */
    fun origin(step: Long, mode: DemodMode, band: BandShortcut?): Long =
        if (band?.receiver?.mode == mode && band.stepHz == step) Math.floorMod(band.entryHz, step)
        else 0L

    private fun pmr(hz: Long, mode: DemodMode, band: BandShortcut?) =
        mode == DemodMode.NFM &&
            hz in 446000000L..446200000L &&
            band != null &&
            band.receiver.mode == mode &&
            band.band.low >= 446000000L &&
            band.band.high <= 446200000L &&
            band.entryHz % 12500L == 6250L &&
            band.stepHz == 12500L

    /** Graph taps snap; explicit entry/digit tuning and future tracking stay precise. */
    fun snap(
        hz: Long,
        step: Long,
        mode: DemodMode,
        trackingActive: Boolean = false,
        rangeHz: LongRange = FrequencyInput.RADIO_RANGE_HZ,
        band: BandShortcut? = KnownBands.match(KnownBands.shortcuts, hz, mode),
    ): Long {
        require(step > 0)
        if (trackingActive) return hz
        if (pmr(hz, mode, band)) {
            val channel = ((hz - 446_006_250).toDouble() / 12500).roundToLong().coerceIn(0, 15)
            return 446_006_250 + channel * 12500
        }
        val origin = origin(step, mode, band)
        return (((hz - origin).toDouble() / step).roundToLong() * step + origin).coerceIn(rangeHz)
    }

    fun stepped(
        hz: Long,
        notches: Long,
        step: Long,
        mode: DemodMode,
        rangeHz: LongRange = FrequencyInput.RADIO_RANGE_HZ,
        band: BandShortcut? = KnownBands.match(KnownBands.shortcuts, hz, mode),
    ): Long {
        require(step > 0)
        if (notches == 0L) return hz
        val pmr = pmr(hz, mode, band)
        val spacing = if (pmr) 12500L else step
        val origin = if (pmr) 446006250L else origin(step, mode, band)
        val remainder = Math.floorMod(hz - origin, spacing)
        val delta =
            if (notches > 0 && remainder != 0L) (notches - 1) * spacing + spacing - remainder
            else if (notches < 0 && remainder != 0L) (notches + 1) * spacing - remainder
            else notches * spacing
        // Band grids align tuning; they must never trap the receiver inside a band.
        return (hz + delta).coerceIn(rangeHz)
    }

    fun digitDelta(place: Long, notches: Int) = place * notches
}
