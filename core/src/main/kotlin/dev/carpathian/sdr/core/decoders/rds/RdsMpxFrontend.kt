package dev.carpathian.sdr.core.decoders.rds

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Streaming RDS 57 kHz receiver at a **real 171000 Hz** FM MPX sample rate.
 *
 * The earlier single-pole 57 kHz downconverter leaked the (potentially much louder) 53 kHz upper
 * stereo sideband into the RDS decision circuit. Mix the complex 57 kHz baseband, then apply a
 * narrow Blackman FIR with a 2.7 kHz cutoff while decimating by nine. The resulting 19 kHz complex
 * baseband has precisely 16 samples/RDS bit and eight samples/Manchester half-bit.
 *
 * The FIR is evaluated only at output ticks (19 kHz), with mirrored primitive buffers: no
 * per-input-sample allocations and no per-block filter resets. Phase/timing acquisition and
 * differential decoding are independent of the absolute carrier phase. All callbacks run on the RDS
 * worker (not RF/audio).
 *
 * bitSample is in **the original 171 kHz MPX clock**, including a 160-sample compensation for the
 * FIR's linear-phase delay. The upstream pipeline maps this clock to 256 kHz WFM discriminator
 * source indices.
 */
class RdsMpxFrontend(private val onBit: (bit: Int, inputSample: Long) -> Unit) {
    companion object {
        private const val INPUT_RATE = 171000
        private const val DECIMATE = 9
        private const val SAMPLES_PER_BIT = 16
        private const val HALF_BIT = SAMPLES_PER_BIT / 2
        private const val TAPS = 321
        private const val FILTER_DELAY = (TAPS - 1) / 2
        private const val CUTOFF = 2700.0
        private val COS = doubleArrayOf(1.0, -0.5, -0.5)
        private val SIN = doubleArrayOf(0.0, -sqrt(3.0) / 2, sqrt(3.0) / 2)
        private val FIR =
            DoubleArray(TAPS) { j ->
                    val x = j - FILTER_DELAY
                    val v =
                        if (x == 0) 2 * CUTOFF / INPUT_RATE
                        else sin(2 * PI * CUTOFF * x / INPUT_RATE) / (PI * x)
                    val window =
                        0.42 - 0.5 * cos(2 * PI * j / (TAPS - 1)) +
                            0.08 * cos(4 * PI * j / (TAPS - 1))
                    v * window
                }
                .let { weights ->
                    val norm = weights.sum()
                    DoubleArray(TAPS) { weights[it] / norm }
                }
    }

    private val historyI = DoubleArray(TAPS * 2)
    private val historyQ = DoubleArray(TAPS * 2)
    private var write = 0
    private var phase = 0
    private val pendingI = ArrayList<Double>(1024)
    private val pendingQ = ArrayList<Double>(1024)
    private var head = 0
    private var index = 0L
    // This is the input clock of pending[0], not a 19 kHz sample count.
    private var startSample = 0L
    private var startKnown = false
    private var aligned = false
    private var lastPhaseI = 0.0
    private var lastPhaseQ = 0.0
    private var havePrevious = false
    private var timingBlocks = 0
    var timingShiftTotal = 0
        private set

    var recoveredBits: Long = 0
        private set

    var synchronizationAttempts: Long = 0
        private set

    var rejectedWindows: Long = 0
        private set

    // Exponentially averaged narrowband (57 kHz) baseband power; diagnostic
    // estimate, NOT a calibrated received signal strength or lock indicator.
    private var basebandPower = 0.0
    private var basebandSamples = 0L
    val narrowbandLevelDb: Float?
        get() =
            if (basebandSamples >= 1000) {
                (10.0 * log10(basebandPower.coerceAtLeast(1e-15))).toFloat()
            } else null

    fun reset() {
        historyI.fill(0.0)
        historyQ.fill(0.0)
        write = 0
        phase = 0
        pendingI.clear()
        pendingQ.clear()
        head = 0
        index = 0
        startSample = 0
        startKnown = false
        aligned = false
        havePrevious = false
        timingBlocks = 0
        lastPhaseI = 0.0
        lastPhaseQ = 0.0
        timingShiftTotal = 0
        recoveredBits = 0
        synchronizationAttempts = 0
        rejectedWindows = 0
        basebandPower = 0.0
        basebandSamples = 0
    }

    fun accept(samples: FloatArray, length: Int = samples.size, firstSample: Long) {
        require(length in 0..samples.size && firstSample >= 0)
        // Validate the whole borrowed input before binding the source clock.
        for (n in 0 until length) require(
            samples[n].isFinite() && kotlin.math.abs(samples[n]) <= 16f
        ) {
            "Invalid MPX sample"
        }
        if (length == 0) {
            if (startKnown) require(index == firstSample) { "MPX source discontinuity" }
            return
        }
        if (!startKnown) {
            startKnown = true
            index = firstSample
            startSample = firstSample + (DECIMATE - 1) - FILTER_DELAY
        }
        require(index == firstSample) { "MPX source discontinuity: reset the frontend" }
        for (n in 0 until length) {
            val sample = samples[n].toDouble()
            val k = (index % 3).toInt()
            val real = sample * COS[k] * 2.0
            val imag = sample * SIN[k] * 2.0
            historyI[write] = real
            historyI[write + TAPS] = real
            historyQ[write] = imag
            historyQ[write + TAPS] = imag
            write = (write + 1) % TAPS
            index++
            if (++phase == DECIMATE) {
                phase = 0
                var iSum = 0.0
                var qSum = 0.0
                for (j in 0 until TAPS) {
                    val coeff = FIR[j]
                    iSum += historyI[write + j] * coeff
                    qSum += historyQ[write + j] * coeff
                }
                basebandPower += 0.001 * (iSum * iSum + qSum * qSum - basebandPower)
                basebandSamples++
                pendingI.add(iSum)
                pendingQ.add(qSum)
                if (pendingI.size - head >= SAMPLES_PER_BIT * 49) process()
            }
        }
        process()
    }

    fun finish() {
        process()
        while (aligned && pendingI.size - head >= SAMPLES_PER_BIT) decodeOneBit()
        compact()
    }

    private fun decodeOneBit() {
        var aI = 0.0
        var aQ = 0.0
        var bI = 0.0
        var bQ = 0.0
        for (j in 0 until HALF_BIT) {
            aI += pendingI[head + j]
            aQ += pendingQ[head + j]
            bI += pendingI[head + j + HALF_BIT]
            bQ += pendingQ[head + j + HALF_BIT]
        }
        if (havePrevious) {
            val product = aI * lastPhaseI + aQ * lastPhaseQ
            val magnitude =
                sqrt((aI * aI + aQ * aQ) * (lastPhaseI * lastPhaseI + lastPhaseQ * lastPhaseQ))
            if (magnitude > 1e-12) {
                val tick = startSample + (head + HALF_BIT) * DECIMATE
                if (tick >= 0) {
                    onBit(if (product < 0) 1 else 0, tick)
                    recoveredBits++
                }
            }
        }
        lastPhaseI = aI
        lastPhaseQ = aQ
        havePrevious = true
        head += SAMPLES_PER_BIT
    }

    private fun process() {
        if (!aligned) {
            if (pendingI.size - head < SAMPLES_PER_BIT * 48) return
            synchronizationAttempts++
            val len = SAMPLES_PER_BIT * 48 + 1
            val prefixI = DoubleArray(len)
            val prefixQ = DoubleArray(len)
            for (i in 0 until len - 1) {
                prefixI[i + 1] = prefixI[i] + pendingI[head + i]
                prefixQ[i + 1] = prefixQ[i] + pendingQ[head + i]
            }
            var bestScore = Double.NEGATIVE_INFINITY
            var bestOffset = 0
            for (offset in 0 until SAMPLES_PER_BIT) {
                var score = 0.0
                var energy = 0.0
                for (j in 0 until 46) {
                    val a = offset + j * SAMPLES_PER_BIT
                    val ai = prefixI[a + HALF_BIT] - prefixI[a]
                    val aq = prefixQ[a + HALF_BIT] - prefixQ[a]
                    val bi = prefixI[a + SAMPLES_PER_BIT] - prefixI[a + HALF_BIT]
                    val bq = prefixQ[a + SAMPLES_PER_BIT] - prefixQ[a + HALF_BIT]
                    score -= ai * bi + aq * bq
                    energy += (ai * ai + aq * aq + bi * bi + bq * bq) * 0.5
                }
                val norm = if (energy > 1e-12) score / energy else -1.0
                if (norm > bestScore) {
                    bestScore = norm
                    bestOffset = offset
                }
            }
            if (bestScore < 0.35) {
                rejectedWindows++
                head += SAMPLES_PER_BIT * 20
                compact()
                return
            }
            head += bestOffset
            aligned = true
        }
        while (pendingI.size - head >= SAMPLES_PER_BIT * 20 + 4) {
            if (timingBlocks == 0 && head >= 2) {
                var bestShift = 0
                var bestEnergy = Double.NEGATIVE_INFINITY
                for (shift in -1..1) {
                    var energy = 0.0
                    for (bit in 0 until 18) {
                        val at = head + shift + bit * SAMPLES_PER_BIT
                        var ai = 0.0
                        var aq = 0.0
                        var bi = 0.0
                        var bq = 0.0
                        for (j in 0 until HALF_BIT) {
                            ai += pendingI[at + j]
                            aq += pendingQ[at + j]
                            bi += pendingI[at + j + HALF_BIT]
                            bq += pendingQ[at + j + HALF_BIT]
                        }
                        val di = ai - bi
                        val dq = aq - bq
                        energy += di * di + dq * dq
                    }
                    if (energy > bestEnergy) {
                        bestEnergy = energy
                        bestShift = shift
                    }
                }
                head += bestShift
                timingShiftTotal += bestShift * DECIMATE
                timingBlocks = 16
            }
            if (timingBlocks > 0) timingBlocks--
            decodeOneBit()
        }
        compact()
    }

    private fun compact() {
        if (head > 512) {
            pendingI.subList(0, head).clear()
            pendingQ.subList(0, head).clear()
            startSample += head.toLong() * DECIMATE
            head = 0
        }
    }
}
