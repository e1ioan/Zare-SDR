package dev.carpathian.sdr.core.decoders.ism

import dev.carpathian.sdr.core.ProcessingRates
import dev.carpathian.sdr.core.decoders.Cu8Input
import kotlin.math.*

/**
 * Reusable worker-owned sparse OOK events. 0=lowStarted, 1=rising, 2=gap threshold. At most one
 * event per 256 kHz output sample; offsets count source complex pairs.
 */
class IsmPulseBatch {
    companion object {
        const val CAPACITY = 4096
    }

    val types = IntArray(CAPACITY)
    val highs = DoubleArray(CAPACITY)
    val gaps = DoubleArray(CAPACITY)
    val offsets = IntArray(CAPACITY)
    var count = 0
}

interface IsmFrontend : AutoCloseable {
    fun process(iq: ByteArray, count: Int, first: Long): IsmPulseBatch
}

/**
 * Same FIR/envelope arithmetic as 0.36.3; omit calls where every pulse parser guard is false.
 * Thresholds must match IsmPulseDecoder.low's activation gates.
 */
class PortableIsmFrontend(private val rate: Int) : IsmFrontend {
    init {
        require(
            dev.carpathian.sdr.core.IqRatePlan.integerDecimable(rate, 256000) &&
                ProcessingRates.coarse(rate) &&
                ProcessingRates.fitsRawBlock(rate)
        )
    }

    private val filter = Filter(rate)
    private val output = IsmPulseBatch()
    private val thresholds =
        doubleArrayOf(
            650.0,
            1250.0,
            1300.0,
            1700.0,
            2400.0,
            2800.0,
            3100.0,
            4000.0,
            5000.0,
            5500.0,
            7500.0,
            9500.0,
            12000.0,
            15000.0,
        )
    private var nextThreshold = 0
    private var initialized = false
    private var smooth = 0.0
    private var noise = 0.0
    private var peak = .004
    private var dcReal = 0.0
    private var dcImag = 0.0
    private var level = false
    private var edge = 0L
    private var highWidth = 0.0
    private var haveHigh = false

    private class Filter(val rate: Int) {
        val factor = rate / 256000
        val taps =
            DoubleArray(16 * factor + 1) { i ->
                    val n = 16 * factor + 1
                    val t = i - (n - 1) / 2
                    val f = 100000.0 / rate
                    (if (t == 0) 2 * f else sin(2 * PI * f * t) / (PI * t)) *
                        (.54 - .46 * cos(2 * PI * i / (n - 1)))
                }
                .also { a ->
                    val sum = a.sum()
                    for (i in a.indices) a[i] /= sum
                }
        private val re = DoubleArray(taps.size)
        private val im = DoubleArray(taps.size)
        private var at = 0
        private var phase = 0
        var real = 0.0
            private set

        var imag = 0.0
            private set

        fun push(r: Double, i: Double): Boolean {
            re[at] = r
            im[at] = i
            at = (at + 1) % re.size
            if (++phase < factor) return false
            phase = 0
            var p = at
            var a = 0.0
            var b = 0.0
            for (k in taps.indices) {
                if (--p < 0) p = re.lastIndex
                a += re[p] * taps[k]
                b += im[p] * taps[k]
            }
            real = a
            imag = b
            return true
        }
    }

    private fun emit(type: Int, high: Double, gap: Double, offset: Int) {
        val n = output.count++
        check(n < IsmPulseBatch.CAPACITY)
        output.types[n] = type
        output.highs[n] = high
        output.gaps[n] = gap
        output.offsets[n] = offset
    }

    override fun process(iq: ByteArray, count: Int, first: Long): IsmPulseBatch {
        require(
            count in 1..16384 &&
                count <= iq.size / 2 &&
                first >= 0 &&
                first <= Long.MAX_VALUE / 2 - count
        )
        if (!initialized) {
            edge = first
            initialized = true
        }
        output.count = 0
        val f = filter
        for (n in 0 until count) {
            val r = Cu8Input.sample(iq[2 * n])
            val i = Cu8Input.sample(iq[2 * n + 1])
            if (!f.push(r, i)) continue
            val tick = first + n
            if (!level) {
                dcReal += (f.real - dcReal) / 8192
                dcImag += (f.imag - dcImag) / 8192
            }
            smooth += (hypot(f.real - dcReal, f.imag - dcImag) - smooth) * .45
            peak =
                max(
                    smooth,
                    noise +
                        (peak - noise) * (if (!level && tick - edge > rate / 100) .9998 else .99999),
                )
            val range = max(.004, peak - noise)
            val threshold =
                max(noise * (if (level) 1.5 else 2.0), noise + range * (if (level) .25 else .45))
            val newLevel = smooth > threshold
            noise += (smooth - noise) * (if (smooth < noise) .02 else .001)
            if (newLevel != level && tick - edge >= rate / 40000) {
                val us = (tick - edge) * 1e6 / rate
                if (level) {
                    highWidth = us
                    haveHigh = true
                    emit(0, highWidth, 0.0, n)
                    nextThreshold = 0
                } else if (haveHigh) {
                    emit(1, highWidth, us, n)
                }
                edge = tick
                level = newLevel
            }
            if (!level && haveHigh && nextThreshold < thresholds.size) {
                val us = (tick - edge) * 1e6 / rate
                if (us >= thresholds[nextThreshold]) {
                    do {
                        nextThreshold++
                    } while (nextThreshold < thresholds.size && us >= thresholds[nextThreshold])
                    emit(2, highWidth, us, n)
                }
            }
        }
        return output
    }

    override fun close() {}
}
