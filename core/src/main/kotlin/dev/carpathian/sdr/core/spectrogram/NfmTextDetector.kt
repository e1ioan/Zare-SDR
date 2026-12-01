package dev.carpathian.sdr.core.spectrogram

import dev.carpathian.sdr.core.textpaint.PaintSpec
import kotlin.math.*

/** One worker owns all DSP state. Times in callbacks are counts on the 8 kHz analysis clock. */
class NfmTextDetector(private val output: Output) {
    interface Output {
        fun sample(value: Float)

        fun start(onset: Long, detected: Long)

        fun end()
    }

    private val fir =
        DoubleArray(97) { k ->
                val x = k - 48
                val fc = 3500.0 / 64000
                (if (x == 0) 2 * fc else sin(2 * PI * fc * x) / (PI * x)) *
                    (.42 - .5 * cos(2 * PI * k / 96) + .08 * cos(4 * PI * k / 96))
            }
            .also {
                val sum = it.sum()
                for (i in it.indices) it[i] /= sum
            }
    private val delay = FloatArray(fir.size * 2)
    private var head = 0
    private var divider = 0

    fun push64k(input: FloatArray, count: Int) {
        for (i in 0 until count) {
            delay[head] = input[i]
            delay[head + fir.size] = input[i]
            if (++head == fir.size) head = 0
            if (++divider == 8) {
                divider = 0
                var sum = 0.0
                for (k in fir.indices) sum += delay[head + k] * fir[k]
                push8k(sum.toFloat())
            }
        }
    }

    private val window = DoubleArray(256) { .5 - .5 * cos(2 * PI * it / 255) }
    private val ring = FloatArray(256)
    private val re = DoubleArray(256)
    private val im = DoubleArray(256)
    private val power = DoubleArray(129)
    private val sorted = DoubleArray(91)
    private val grids = arrayOf(Grid(PaintSpec.AUDIO_BLOCK), Grid(PaintSpec.AUDIO_SCRIPT))
    private var samples = 0L
    private var active = false
    private var lastPaint = 0L
    private var frame = 0L

    /** Throw away partial FIR, FFT and classification history at a source-clock boundary. */
    fun reset() {
        if (active) output.end()
        active = false
        lastPaint = 0
        samples = 0
        frame = 0
        head = 0
        divider = 0
        delay.fill(0f)
        // Analysis waits for 256 new samples and only consults masks since the new frame zero.
    }

    fun push8k(value: Float) {
        output.sample(value)
        ring[(samples.toInt() and 255)] = value
        samples++
        if (samples < 256 || samples % 64 != 0L) return
        for (i in re.indices) re[i] = ring[((samples + i).toInt() and 255)] * window[i]
        im.fill(0.0)
        fft(re, im)
        var maximum = 0.0
        for (i in 7..101) {
            power[i] = re[i] * re[i] + im[i] * im[i]
            maximum = max(maximum, power[i])
        }
        for (i in sorted.indices) sorted[i] = power[9 + i]
        sorted.sort()
        val threshold = maxOf(1e-12, sorted[22] * 16, maximum * .004)
        for (grid in grids) grid.begin()
        var total = 0.0
        for (k in 10..96) {
            val p = power[k]
            if (
                p <= threshold ||
                    p < power[k - 1] ||
                    p <= power[k + 1] ||
                    p < 2.5 * min(power[k - 2], power[k + 2])
            )
                continue
            val low = ln(max(1e-30, power[k - 1]))
            val mid = ln(p)
            val high = ln(max(1e-30, power[k + 1]))
            val delta = (.5 * (low - high) / (low - 2 * mid + high)).coerceIn(-.5, .5)
            val hz = (k + delta) * 31.25
            total += p
            for (grid in grids) grid.peak(hz, p, frame, re, im)
        }
        var onset = Long.MAX_VALUE
        for (grid in grids) {
            grid.finish(frame, total)
            if (frame % 4 == 0L) {
                val first = grid.firstPaint(frame)
                if (first >= 0) onset = min(onset, first * 64)
            }
        }
        frame++
        if (!active && onset != Long.MAX_VALUE) {
            active = true
            lastPaint = samples
            output.start(onset, samples)
        }
        if (active) {
            if (onset != Long.MAX_VALUE) lastPaint = samples
            // Bridge the generator’s 800 ms inter-piece and inter-repeat pauses.
            if (samples - lastPaint >= 12_800) {
                active = false
                output.end()
            }
        }
    }

    private class Grid(spec: PaintSpec) {
        val step = spec.rowHz
        val low = spec.rowHz(spec.rows - 1, spec.rows)
        val rows = spec.rows
        val masks = IntArray(48)
        var mask = 0
        var matched = 0.0

        fun begin() {
            mask = 0
            matched = 0.0
        }

        private val phaseR = DoubleArray(48 * rows)
        private val phaseI = DoubleArray(48 * rows)
        private val sumR = DoubleArray(rows)
        private val sumI = DoubleArray(rows)
        private val times = IntArray(rows)
        private val earliest = LongArray(rows)
        private val latest = LongArray(rows)

        fun peak(hz: Double, power: Double, frame: Long, re: DoubleArray, im: DoubleArray) {
            val row = ((hz - low) / step).roundToInt()
            if (row !in 0 until rows || abs(hz - (low + row * step)) > 11.0) return
            mask = mask or (1 shl row)
            matched += power
            val f = low + row * step
            val bin = (f / 31.25).roundToInt()
            // All carrier rows repeat their phase in four seconds (500 analysis hops).
            val angle = 2 * PI * f * (frame % 500) * 64 / 8000
            val mag = hypot(re[bin], im[bin]).coerceAtLeast(1e-15)
            val c = cos(angle) / mag
            val s = sin(angle) / mag
            val ix = (frame % 48).toInt() * rows + row
            phaseR[ix] = re[bin] * c + im[bin] * s
            phaseI[ix] = im[bin] * c - re[bin] * s
        }

        fun finish(frame: Long, total: Double) {
            val accepted = if (total > 0 && matched >= .77 * total) mask else 0
            masks[(frame % masks.size).toInt()] = accepted
        }

        private val seen = IntArray(48)

        fun firstPaint(frame: Long): Long {
            var multiToneFrames = 0
            var threeToneFrames = 0
            var changes = 0
            var last = 0
            var rowsSeen = 0
            var recurringRows = 0
            var risingRows = 0
            var distinctPatterns = 0
            var first = -1L
            var lastMatch = -100L
            times.fill(0)
            sumR.fill(0.0)
            sumI.fill(0.0)
            for (i in max(0L, frame - masks.size + 1)..frame) {
                val m = masks[(i % masks.size).toInt()]
                if (m == 0) {
                    last = 0
                    continue
                }
                if (i - lastMatch > 9) {
                    multiToneFrames = 0
                    threeToneFrames = 0
                    changes = 0
                    rowsSeen = 0
                    recurringRows = 0
                    risingRows = 0
                    distinctPatterns = 0
                    first = i
                    times.fill(0)
                    sumR.fill(0.0)
                    sumI.fill(0.0)
                }
                lastMatch = i
                val count = Integer.bitCount(m)
                if (count >= 2) multiToneFrames++
                if (count >= 3) threeToneFrames++
                if (m != last) {
                    changes++
                    val rising = m and last.inv()
                    recurringRows = recurringRows or (risingRows and rising)
                    risingRows = risingRows or rising
                    var k = 0
                    while (k < distinctPatterns && seen[k] != m) k++
                    if (k == distinctPatterns) seen[distinctPatterns++] = m
                }
                var bits = m
                while (bits != 0) {
                    val row = Integer.numberOfTrailingZeros(bits)
                    bits = bits and (bits - 1)
                    val ix = (i % 48).toInt() * rows + row
                    if (times[row]++ == 0) earliest[row] = i
                    latest[row] = i
                    sumR[row] += phaseR[ix]
                    sumI[row] += phaseI[ix]
                }
                rowsSeen = rowsSeen or m
                last = m
            }
            if (
                frame - lastMatch > 2 ||
                    multiToneFrames < 11 ||
                    threeToneFrames < 5 ||
                    changes < 9 ||
                    distinctPatterns < 8 ||
                    Integer.bitCount(rowsSeen) < 6 ||
                    Integer.bitCount(recurringRows) < 3 ||
                    multiToneFrames < (frame - first) * .48
            )
                return -1
            // A painted row resumes with the same carrier phase on later strokes. Speech
            // harmonics can cross the grid but seldom keep several independent rows coherent.
            var coherent = 0
            var repeated = 0
            for (row in times.indices) {
                val rowFrames = times[row]
                if (
                    rowFrames >= 5 &&
                        latest[row] - earliest[row] >= 10 &&
                        hypot(sumR[row], sumI[row]) >= rowFrames * .91
                ) {
                    coherent++
                    if ((recurringRows and (1 shl row)) != 0) repeated++
                }
            }
            return if (coherent >= 4 && repeated >= 3) first else -1
        }
    }
}
