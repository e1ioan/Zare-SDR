package dev.carpathian.sdr.core.decoders.ism

import dev.carpathian.sdr.core.decoders.IqClock
import java.util.Arrays
import kotlin.math.roundToInt

/** Copied native discriminator grid, not raw IQ. One bounded grid per RF channel. */
class IsmFskBatch {
    companion object {
        // Keep the existing two-channel JNI transfer capacity; only the tuned
        // weather channel is produced/accepted.
        const val CHANNELS = 2
        const val CAPACITY = 8192
        const val IDLE = Short.MIN_VALUE

        fun stride(rate: Int) = dev.carpathian.sdr.core.ProcessingRates.fskStride(rate)

        fun taps(rate: Int) = 16 * stride(rate) + 1
    }

    val values = ShortArray(CHANNELS * CAPACITY)
    /** Channels, count per channel, first source offset, complex-sample stride. */
    val meta = IntArray(4)
    val centers = LongArray(CHANNELS)

    internal fun validate(clock: IqClock, elapsed: Long, count: Int) {
        val stride = stride(clock.sampleRate)
        require(meta[0] == 1 && meta[3] == stride)
        val expected = ((elapsed + count) / stride - elapsed / stride).toInt()
        require(meta[1] == expected && expected in 0..CAPACITY)
        require(meta[2] == if (expected == 0) 0 else stride - 1 - (elapsed % stride).toInt())
        require(centers[0] == clock.hardwareCenterHz)
    }
}

/**
 * Observed carrier regions only. Recover run duration against each qualified symbol period instead
 * of accumulating a free-running absolute clock error. Threshold/clock hypotheses are finite;
 * CRC/format verification is mandatory. Neither partial data nor CRC-driven bit repair is
 * permitted.
 */
internal class IsmFskBurstDemod(private val rate: Int) {
    companion object {
        private const val MAX_SAMPLES = 65536 // 128..131 ms at the discriminator grid
        private const val MAX_BITS = 16384
        private val OFFSETS = doubleArrayOf(0.0, -.08, .08, -.16, .16)
        private val CLOCKS = doubleArrayOf(1.0, .995, 1.005, .99, 1.01, .985, 1.015)
        // Only qualified weather-sensor symbol periods. Wireless M-Bus is
        // deliberately not demodulated or published.
        private val PERIODS = doubleArrayOf(124.0, 58.0)
    }

    private val input = ShortArray(MAX_SAMPLES)
    private val sorted = ShortArray(MAX_SAMPLES)
    private val lengths = DoubleArray(MAX_SAMPLES)
    private val levels = BooleanArray(MAX_SAMPLES)
    private val bits = BooleanArray(MAX_BITS)
    private var size = 0
    private var overlong = false
    var bursts = 0L
        private set

    var discardedLong = 0L
        private set

    fun push(value: Short): List<IsmReading> {
        if (value != IsmFskBatch.IDLE) {
            if (size < input.size && !overlong) input[size++] = value
            else if (!overlong) {
                overlong = true
                discardedLong++
            }
            return emptyList()
        }
        return finishObserved()
    }

    /** Natural EOF may validate already observed complete data, never pad missing symbols. */
    fun finishObserved(): List<IsmReading> {
        val n = size
        size = 0
        val discard = overlong
        overlong = false
        if (discard || n < 200) return emptyList()
        bursts++
        return decode(n)
    }

    // Sort only at a completed gate, with owned fixed scratch. Estimate the
    // two observed frequency levels using robust cluster medians.
    private fun decode(n: Int): List<IsmReading> {
        input.copyInto(sorted, endIndex = n)
        Arrays.sort(sorted, 0, n)
        var lo = sorted[n * 15 / 100].toDouble()
        var hi = sorted[n * 85 / 100].toDouble()
        repeat(6) {
            val mid = (lo + hi) * .5
            var l = 0
            var h = n
            while (l < h) {
                val m = (l + h) / 2
                if (sorted[m] < mid) l = m + 1 else h = m
            }
            if (l >= 2 && n - l >= 2) {
                lo = sorted[(l - 1) / 2].toDouble()
                hi = sorted[l + (n - l - 1) / 2].toDouble()
            }
        }
        // Units: phase/pi, so one unit equals rate/(2*32767) Hz.
        val separation = hi - lo
        if (separation * rate / (2 * 32767) !in 5000.0..200000.0) return emptyList()
        val mid = (lo + hi) * .5
        for (periodUs in PERIODS) for (delta in OFFSETS) {
            val threshold = mid + delta * separation
            var edge = 0.0
            var level = input[0] >= threshold
            var runs = 0
            for (i in 1 until n) {
                val new = input[i] >= threshold
                if (new != level) {
                    val a = input[i - 1].toDouble()
                    val b = input[i].toDouble()
                    val next = i - 1 + (threshold - a) / (b - a)
                    lengths[runs] = next - edge
                    levels[runs++] = level
                    level = new
                    edge = next
                }
            }
            lengths[runs] = n - edge
            levels[runs++] = level
            for (clock in CLOCKS) {
                val period = rate * periodUs / 1e6 / clock
                var count = 0
                var valid = true
                for (i in 0 until runs) {
                    val k = (lengths[i] / period).roundToInt()
                    if (k > 300 || count + k > bits.size) {
                        valid = false
                        break
                    }
                    Arrays.fill(bits, count, count + k, levels[i])
                    count += k
                }
                if (!valid || count < 120) continue
                for (polarity in 0..1) {
                    val wire = FskWire(bits, count, polarity != 0)
                    val found = IsmFskWeatherProtocols.find(wire, periodUs == 58.0)
                    if (found.isNotEmpty()) return found
                }
            }
        }
        return emptyList()
    }
}

/** One burst owner per native branch; construction/reset is at an epoch boundary. */
internal class IsmFskDecoder(private val clock: IqClock) {
    private val stride = IsmFskBatch.stride(clock.sampleRate)
    private val lane = IsmFskBurstDemod(clock.sampleRate / stride)
    private var lastSample = -1L
    val bursts
        get() = lane.bursts

    val discardedLong
        get() = lane.discardedLong

    fun process(batch: IsmFskBatch, first: Long, emit: (IsmReading, Long, Long) -> Unit) {
        for (i in 0 until batch.meta[1]) {
            val readings = lane.push(batch.values[i])
            val sample = first + batch.meta[2] + i.toLong() * stride
            lastSample = sample
            if (readings.isEmpty()) continue
            // Gate-close observation, corrected for fixed FIR delay. No
            // guessed packet-start or UTC. All reports are current-block events.
            val corrected = 2 * sample - (IsmFskBatch.taps(clock.sampleRate) - 1)
            if (corrected < 0) continue
            for (r in readings) emit(
                r.copy(channelCenterHz = clock.hardwareCenterHz),
                sample,
                corrected,
            )
        }
    }

    fun finish(lastComplex: Long, emit: (IsmReading, Long, Long) -> Unit) {
        val corrected = 2 * lastSample - (IsmFskBatch.taps(clock.sampleRate) - 1)
        if (corrected < 0) return
        for (r in lane.finishObserved()) emit(
            r.copy(channelCenterHz = clock.hardwareCenterHz),
            lastComplex,
            corrected,
        )
    }
}
