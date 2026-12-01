package dev.carpathian.sdr.core.decoders.rs41

import dev.carpathian.sdr.core.ProcessingRates
import dev.carpathian.sdr.core.decoders.Cu8Input
import kotlin.math.*

/** Worker-owned reusable output; offsets count original complex input samples. */
class Rs41DemodulatedBatch(val samples: DoubleArray, val offsets: IntArray, var count: Int = 0)

interface Rs41Frontend : AutoCloseable {
    fun process(iq: ByteArray, count: Int): Rs41DemodulatedBatch
}

/** Portable decimation/discriminator with the common Float-normalized input contract. */
class PortableRs41Frontend(rate: Int) : Rs41Frontend {
    private val output = Rs41DemodulatedBatch(DoubleArray(1024), IntArray(1024))
    private var prevR = 0.0
    private var prevI = 0.0
    private var havePrev = false
    private val filter: ComplexFir

    init {
        require(
            dev.carpathian.sdr.core.IqRatePlan.integerDecimable(rate, 64000) &&
                ProcessingRates.coarse(rate) &&
                ProcessingRates.fitsRawBlock(rate)
        )
        val factor = rate / 64000
        val length = 32 * factor + 1
        val taps =
            DoubleArray(length) { i ->
                val t = i - (length - 1) / 2
                val f = 12000.0 / rate
                (if (t == 0) 2 * f else sin(2 * PI * f * t) / (PI * t)) *
                    (.54 - .46 * cos(2 * PI * i / (length - 1)))
            }
        val total = taps.sum()
        for (i in taps.indices) taps[i] /= total
        filter = ComplexFir(taps, factor)
    }

    private class ComplexFir(val taps: DoubleArray, val factor: Int) {
        private val re = DoubleArray(taps.size)
        private val im = DoubleArray(taps.size)
        private var at = 0
        private var phase = 0
        var real = 0.0
            private set

        var imaginary = 0.0
            private set

        fun push(r: Double, i: Double): Boolean {
            re[at] = r
            im[at] = i
            at = (at + 1) % re.size
            if (++phase < factor) return false
            phase = 0
            var a = at
            var sr = 0.0
            var si = 0.0
            for (k in taps.indices) {
                if (--a < 0) a = re.lastIndex
                sr += re[a] * taps[k]
                si += im[a] * taps[k]
            }
            real = sr
            imaginary = si
            return true
        }
    }

    override fun process(iq: ByteArray, count: Int): Rs41DemodulatedBatch {
        require(count in 1..16384 && count <= iq.size / 2)
        output.count = 0
        for (n in 0 until count) {
            val r = Cu8Input.sample(iq[2 * n])
            val i = Cu8Input.sample(iq[2 * n + 1])
            if (!filter.push(r, i)) continue
            val x = filter.real
            val y = filter.imaginary
            if (havePrev) {
                output.samples[output.count] = atan2(y * prevR - x * prevI, x * prevR + y * prevI)
                output.offsets[output.count++] = n
            }
            prevR = x
            prevI = y
            havePrev = true
        }
        return output
    }

    override fun close() {}
}
