package dev.carpathian.sdr.core.decoders.rs41

import kotlin.math.*

/**
 * Original NRZ synchronizer/clock bank, accepts FM discriminator samples. This is shared by the IQ
 * frontend and offline original-rate WAV harness. No audio speaker clock; serial 4800 bit/s, LSB
 * first, polarity auto-detect.
 */
internal class Rs41Demodulator(
    private val rate: Int,
    private val onRejected: (() -> Unit)? = null,
    private val emit: (Rs41Frame, Long) -> Unit,
) {
    init {
        require(rate in 16000..192000)
    }

    var syncCount = 0L
        private set

    var frameAttempts = 0L
        private set

    private val taps =
        DoubleArray((rate / 1000) or 1) { i ->
                val n = (rate / 1000) or 1
                val t = i - (n - 1) / 2
                val f = 3000.0 / rate
                (if (t == 0) 2 * f else sin(2 * PI * f * t) / (PI * t)) *
                    (.54 - .46 * cos(2 * PI * i / (n - 1)))
            }
            .also { a ->
                val s = a.sum()
                for (i in a.indices) a[i] /= s
            }
    val delaySamples = (taps.size - 1) / 2
    private val history = DoubleArray(taps.size)
    private var pos = 0
    private var mean = 0.0
    private var previous = false
    private var have = false
    private val clocks = Array(8) { Clock(it / 8.0) }
    private val sync =
        java.lang.Long.parseUnsignedLong(
            "0000100001101101010100111000100001000100011010010100100000011111",
            2,
        )

    private inner class Clock(initial: Double) {
        var phase = initial
        var sum = 0.0
        var shift = 0L
        var count = 0
        var buffer: ByteArray? = null
        var byte = 0
        var bit = 0
        var at = 8
        var size = 320
        var invert = false

        fun push(value: Double, transition: Boolean, sample: Long) {
            if (transition && buffer == null) {
                val error = if (phase > .5) phase - 1 else phase
                phase -= error * .12
            }
            sum += value
            phase += 4800.0 / rate
            if (phase >= 1) {
                phase -= 1
                consume(sum >= 0, sample)
                sum = 0.0
            }
        }

        fun consume(level: Boolean, sample: Long) {
            shift = (shift shl 1) or (if (level) 1L else 0L)
            count = minOf(count + 1, 64)
            val normalErrors = java.lang.Long.bitCount(shift xor sync)
            val invertedErrors = 64 - normalErrors
            if (count == 64 && minOf(normalErrors, invertedErrors) <= 3) {
                syncCount++
                invert = invertedErrors < normalErrors
                buffer = ByteArray(518)
                for (j in 0..7) {
                    var v = 0
                    for (i in 0..7) {
                        val bit = ((shift ushr (63 - j * 8 - i)) and 1L) != 0L
                        if (bit != invert) v = v or (1 shl i)
                    }
                    buffer!![j] = v.toByte()
                }
                at = 8
                bit = 0
                byte = 0
                size = 320
                return
            }
            val b = buffer ?: return
            if (level != invert) byte = byte or (1 shl bit)
            if (++bit != 8) return
            b[at] = byte.toByte()
            at++
            byte = 0
            bit = 0
            if (at == 57) {
                val decoded = Rs41Protocol.whiten(b.copyOf(57))[56].toInt() and 255
                size =
                    if (Integer.bitCount(decoded xor 0xf0) < Integer.bitCount(decoded xor 0x0f)) 518
                    else 320
            }
            if (at == size) {
                frameAttempts++
                val decoded = Rs41Protocol.whiten(b.copyOf(size))
                val frame = Rs41Protocol.decode(decoded)
                if (frame != null) emit(frame, sample) else onRejected?.invoke()
                buffer = null
            }
        }
    }

    fun push(value: Double, sample: Long) {
        history[pos] = value
        pos = (pos + 1) % history.size
        var at = pos
        var filtered = 0.0
        for (k in taps.indices) {
            if (--at < 0) at = history.lastIndex
            filtered += history[at] * taps[k]
        }
        mean += (filtered - mean) * (.001 * 64000 / rate)
        val v = filtered - mean
        val level = v >= 0
        val transition = have && level != previous
        for (c in clocks) c.push(v, transition, sample)
        previous = level
        have = true
    }
}
