package dev.carpathian.sdr.core

import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.pow

/**
 * Display-only exponential power averaging, with α=0.3 at a 50 ms FFT interval. Never changes IQ,
 * audio or waterfall measurements. One instance per FFT worker. Reset on a hardware-center change
 * or sample-time gap to avoid stale RF peaks.
 */
class SpectrumSmoother {
    private var power = DoubleArray(0)
    private var previousTime = Long.MIN_VALUE
    private var previousCenter = Long.MIN_VALUE

    fun reset() {
        previousTime = Long.MIN_VALUE
        previousCenter = Long.MIN_VALUE
    }

    fun process(bins: FloatArray, sampleTimeNs: Long, centerHz: Long): FloatArray {
        val elapsed = if (previousTime == Long.MIN_VALUE) 0L else sampleTimeNs - previousTime
        val reset =
            bins.size != power.size ||
                centerHz != previousCenter ||
                elapsed <= 0 ||
                elapsed > 500_000_000L
        if (power.size != bins.size) power = DoubleArray(bins.size)
        val alpha = 1 - exp(-elapsed.coerceAtLeast(0) / 140_183_662.6)
        val result = FloatArray(bins.size)
        bins.forEachIndexed { index, db ->
            if (!db.isFinite()) {
                power[index] = Double.NaN
                result[index] = Float.NaN
            } else {
                val value = 10.0.pow(db.coerceIn(-200f, 20f) / 10.0)
                val old = power[index]
                power[index] = if (reset || !old.isFinite()) value else old + alpha * (value - old)
                result[index] = (10 * log10(power[index].coerceAtLeast(1e-20))).toFloat()
            }
        }
        previousTime = sampleTimeNs
        previousCenter = centerHz
        return result
    }
}
