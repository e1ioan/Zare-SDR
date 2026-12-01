package dev.carpathian.sdr.core.decoders.rds

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Streaming 256000 -> 171000 Hz FIR rational converter for genuine WFM MPX. The 81-tap
 * Blackman-windowed 70 kHz sinc is applied before downsampling: content above output Nyquist is
 * rejected, not linearly interpolated/aliased. No per-block phase reset; every output has a
 * segment-relative sample index. Input is borrowed. Output buffer is reused and borrowed for
 * callback duration. The extra 40 input-frame lookahead is filter latency only; the output clock is
 * defined at the kernel center (and does NOT include that lookahead). Single worker thread only; no
 * DSP/acquisition callback ownership.
 */
class RdsMpxResampler(private val output: (FloatArray, Long, Int) -> Unit) {
    companion object {
        const val INPUT_RATE = 256000
        const val OUTPUT_RATE = 171000
        const val TAPS = 81
        const val CUTOFF_HZ = 70000
        private const val HALF = TAPS / 2
        private const val RING = 256
        private const val BLOCK = 1024
    }

    private val filters =
        Array(OUTPUT_RATE / 1000) { phase ->
            val fractional = phase.toDouble() / (OUTPUT_RATE / 1000)
            val weights =
                DoubleArray(TAPS) { j ->
                    val t = (j - HALF).toDouble() - fractional
                    val cutoff = CUTOFF_HZ.toDouble() / INPUT_RATE
                    val sinc = if (t == 0.0) 2 * cutoff else sin(2 * PI * cutoff * t) / (PI * t)
                    val window =
                        0.42 - 0.5 * cos(2 * PI * j / (TAPS - 1)) +
                            0.08 * cos(4 * PI * j / (TAPS - 1))
                    sinc * window
                }
            val sum = weights.sum()
            FloatArray(TAPS) { i -> (weights[i] / sum).toFloat() }
        }
    private val history = FloatArray(RING)
    private val block = FloatArray(BLOCK)
    private var blockLength = 0
    private var blockFirst = 0L
    private var inputCount = 0L
    private var outputCount = 0L
    private var sourceFirst: Long? = null
    private var stopped = false

    val producedSamples: Long
        get() = outputCount

    val receivedSamples: Long
        get() = inputCount

    fun reset() {
        history.fill(0f)
        blockLength = 0
        inputCount = 0
        outputCount = 0
        sourceFirst = null
        stopped = false
    }

    /** Exact original source sample index, not a synthetic resampler output tick. */
    fun accept(samples: FloatArray, firstSourceSample: Long, length: Int = samples.size) {
        check(!stopped)
        require(length in 0..samples.size && firstSourceSample >= 0)
        for (i in 0 until length) require(
            samples[i].isFinite() && kotlin.math.abs(samples[i]) <= 16f
        )
        val base = sourceFirst
        if (base == null) sourceFirst = firstSourceSample
        else
            require(Math.addExact(base, inputCount) == firstSourceSample) {
                "MPX source gap; reset the segment"
            }
        for (i in 0 until length) {
            history[(inputCount % RING).toInt()] = samples[i]
            inputCount++
            produce(false)
        }
        flush() // Source block boundary never changes filter phase or output timestamps.
    }

    fun finish() {
        if (stopped) return
        stopped = true
        produce(true)
        flush()
    }

    private fun flush() {
        if (blockLength != 0) {
            output(block, blockFirst, blockLength)
            blockLength = 0
        }
    }

    private fun produce(eof: Boolean) {
        val limit =
            if (eof) (inputCount * OUTPUT_RATE + INPUT_RATE - 1) / INPUT_RATE else Long.MAX_VALUE
        while (outputCount < limit) {
            val whole = outputCount / (OUTPUT_RATE / 1000)
            val part = outputCount % (OUTPUT_RATE / 1000)
            // 256/171 is reduced; the fractional kernel phase repeats every 171 output samples.
            val numerator = part * (INPUT_RATE / 1000)
            val center = whole * (INPUT_RATE / 1000) + numerator / (OUTPUT_RATE / 1000)
            val phase = (numerator % (OUTPUT_RATE / 1000)).toInt()
            if (!eof && center + HALF >= inputCount) return
            // Never read a ring entry before its first initialization or after wrap-around.
            val coefs = filters[phase]
            var sum = 0.0
            for (j in 0 until TAPS) {
                val position = center + j - HALF
                val sample =
                    if (position < 0 || position >= inputCount) 0f
                    else history[(position % RING).toInt()]
                sum += sample * coefs[j]
            }
            if (blockLength == 0) blockFirst = outputCount
            block[blockLength++] = sum.toFloat()
            outputCount++
            if (blockLength == BLOCK) flush()
        }
    }
}
