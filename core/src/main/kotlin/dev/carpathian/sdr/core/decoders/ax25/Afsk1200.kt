package dev.carpathian.sdr.core.decoders.ax25

import kotlin.math.*

/**
 * Bell 202: 1200/2200 Hz, 1200 baud. One streaming quadrature detector feeds bounded tone-level and
 * sampling-phase hypotheses. Each hypothesis uses the same strict HDLC/FCS parser; they are
 * combined only after validation. No resampling, bit repair or padding. The causal observation
 * window delays detection by about half a symbol. onFrame tick remains the original source sample
 * at detection of the closing flag.
 */
class Afsk1200(val sampleRate: Int, private val onFrame: (Ax25Frame, Long) -> Unit) {
    init {
        require(sampleRate in 8000..96000)
    }

    private val window = (sampleRate / 1200.0).roundToInt()

    private class Tone(rate: Int, hz: Double, size: Int) {
        private val c = cos(2 * PI * hz / rate)
        private val s = sin(2 * PI * hz / rate)
        private var x = 1.0
        private var y = 0.0
        private val re = DoubleArray(size)
        private val im = DoubleArray(size)
        private var pos = 0
        private var sumRe = 0.0
        private var sumIm = 0.0
        private var ticks = 0

        fun push(sample: Double): Double {
            sumRe -= re[pos]
            sumIm -= im[pos]
            re[pos] = sample * x
            im[pos] = sample * y
            sumRe += re[pos]
            sumIm += im[pos]
            pos = (pos + 1) % re.size
            val next = x * c - y * s
            y = y * c + x * s
            x = next
            if (++ticks == 4096) {
                val norm = hypot(x, y)
                x /= norm
                y /= norm
                ticks = 0
            }
            return sumRe * sumRe + sumIm * sumIm
        }
    }

    private var mark = Tone(sampleRate, 1200.0, window)
    private var space = Tone(sampleRate, 2200.0, window)
    private var sample = 0L
    private var seen = 0
    private var lastFrame: ByteArray? = null
    private var lastEnd = -1L

    private inner class Clock(val spaceWeight: Double, val samplePhase: Double) {
        var phase = 0.0
        var previousDecision = false
        var tone = false
        var haveTone = false
        val hdlc = HdlcFramer { frame ->
            val bytes = frame.copyWire()
            // Same closing flag can be recovered by several clocks; real repetitions survive.
            if (
                lastEnd < 0 ||
                    sample - lastEnd > sampleRate / 600 ||
                    lastFrame?.contentEquals(bytes) != true
            ) {
                lastEnd = sample
                lastFrame = bytes
                onFrame(frame, sample)
            }
        }

        fun push(markEnergy: Double, spaceEnergy: Double) {
            val value = markEnergy > spaceEnergy * spaceWeight
            val transition = value != previousDecision
            previousDecision = value
            if (transition) {
                val error = if (phase > 0.5) phase - 1 else phase
                phase -= error * 0.12
            }
            val before = phase
            phase += 1200.0 / sampleRate
            if (before < samplePhase && phase >= samplePhase) {
                if (haveTone) hdlc.bit(value == tone)
                tone = value
                haveTone = true
            }
            if (phase >= 1) phase -= 1
        }
    }

    // Different initial phases all converge during a long flag preamble, losing their diversity.
    // Preserve distinct sampling positions instead. Tone-level hypotheses tolerate TX/RX emphasis
    // and unequal correlator responses without changing the radio's audio or accepting bad FCS.
    private fun newClocks(): Array<Clock> {
        val weights = doubleArrayOf(0.25, 0.5, 1.0, 2.0, 4.0)
        val positions = doubleArrayOf(0.4, 0.5, 0.6)
        return Array(weights.size * positions.size) {
            Clock(weights[it / positions.size], positions[it % positions.size])
        }
    }

    private var clocks = newClocks()

    fun reset() {
        mark = Tone(sampleRate, 1200.0, window)
        space = Tone(sampleRate, 2200.0, window)
        clocks = newClocks()
        seen = 0
        lastFrame = null
        lastEnd = -1
    }

    /** Caller validates the whole block before invoking; no retained borrowed input. */
    internal fun processValidated(pcm: FloatArray, count: Int, first: Long) {
        for (i in 0 until count) {
            sample = first + i
            val m = mark.push(pcm[i].toDouble())
            val s = space.push(pcm[i].toDouble())
            if (seen < window) {
                seen++
                if (seen < window) continue
            }
            for (clock in clocks) clock.push(m, s)
        }
    }
}
