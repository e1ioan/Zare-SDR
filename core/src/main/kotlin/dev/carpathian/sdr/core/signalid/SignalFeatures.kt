package dev.carpathian.sdr.core.signalid

import kotlin.math.*

/**
 * All plot x coordinates are milliseconds relative to the first original IQ sample of this segment.
 */
data class SignalPlot(
    val startMs: Double,
    val stepMs: Double,
    val values: FloatArray,
    val unit: String,
    val markers: List<Double> = emptyList(),
    val sampleOffsets: IntArray? = null,
) {
    fun timeAt(index: Int) = startMs + stepMs * (sampleOffsets?.get(index) ?: index)

    val endMs: Double
        get() = if (values.isEmpty()) startMs else timeAt(values.lastIndex)
}

data class SignalFeatures(
    val family: String,
    val count: Int,
    val widthMs: Double?,
    val spacingMs: Double?,
    val spreadMs: Double?,
    val repeating: Boolean,
    val lowHz: Double?,
    val highHz: Double?,
    val baud: Double?,
    val occupiedHz: Double?,
    val power: SignalPlot?,
    val excerpt: SignalPlot?,
    val selectedStartMs: Double?,
    val selectedWidthMs: Double?,
    val displayedBursts: Int,
    /**
     * Frozen power samples on the original analysis clock, independent of the automatic excerpt.
     */
    val envelope: SignalPlot? = null,
    /** The narrow channel only, on the same clock as the frozen envelope. */
    @Transient val analysisIq: FrozenSignalIq? = null,
)

private fun DoubleArray.q(p: Double) = if (isEmpty()) 0.0 else this[((size - 1) * p).roundToInt()]

private fun List<Double>.median() = sorted().let { (it[(size - 1) / 2] + it[size / 2]) * .5 }

private fun db(p: Double) = 10 * log10(max(1e-16, p))

/**
 * Convert residual (time-aligned broad minus narrow IQ) power to equivalent selected-channel noise.
 * Production obtains both values from the native filter plans. Defaults are for already calibrated
 * inputs (wide FFT boxes and standalone feature fixtures).
 */
data class SignalNoiseModel(
    val scale: Double = 1.0,
    val guardHz: Double = Double.POSITIVE_INFINITY,
) {
    init {
        require(scale.isFinite() && scale > 0 && guardHz > 0)
    }

    val weakGuard: Boolean
        get() = guardHz < 3000.0

    // Narrow filters have fewer independent noise samples in each 1 ms bin. Require
    // a longer onset at the smallest bandwidths to avoid counting noise excursions
    // as bursts after correcting the formerly excessive guard multiplier. Keep the
    // first qualifying bin as the measured start; this is detection, not smoothing.
    val onsetBins: Int
        get() = ceil(6500.0 / (scale * guardHz)).toInt().coerceIn(2, 6)

    /** A low residual relative to the quiet percentile can still reveal a centered carrier. */
    fun resolvedFloor(quiet: Double, guard: Double): Double =
        if (!weakGuard || guard < quiet * .4) guard else quiet
}

/** Five seconds of bounded selected-channel measurements, never the source-rate IQ. */
class SignalFeatureMeter(
    private val clockDelayMs: Double,
    private val edgeHz: Double,
    private val retainComplex: Boolean = true,
    private val noiseModel: SignalNoiseModel = SignalNoiseModel(),
) {
    private val energy = DoubleArray(5001)
    private val background = DoubleArray(energy.size)
    private var bins = 0
    private var sub = 0
    private var pSum = 0.0
    private var noiseSum = 0.0
    private val tile = FloatArray(2048 * 4)
    private var seen = 0
    private var envelopePower: FloatArray? = null
    private var analysisIq: FloatArray? = null

    private class Excerpt {
        val iq = FloatArray(8192)
        var first = 0
        var score = 0.0
        var count = 0
    }

    private val best = Array(20) { Excerpt() }

    fun push(iq: FloatArray, count: Int) {
        if (count == 0) return
        val envelope = envelopePower ?: FloatArray(5 * 64000).also { envelopePower = it }
        val complex =
            if (retainComplex) analysisIq ?: FloatArray(2 * envelope.size).also { analysisIq = it }
            else null
        for (n in 0 until count) {
            val at = 4 * n
            val i = iq[at].toDouble()
            val q = iq[at + 1].toDouble()
            val di = iq[at + 2] - i
            val dq = iq[at + 3] - q
            val power = i * i + q * q
            pSum += power
            if (seen < envelope.size) {
                envelope[seen] = power.toFloat()
                if (complex != null) {
                    complex[2 * seen] = iq[at]
                    complex[2 * seen + 1] = iq[at + 1]
                }
            }
            // Residual energy, scaled by the actual selected/guard noise bandwidth ratio.
            noiseSum += (di * di + dq * dq) * noiseModel.scale
            val pos = (seen % 2048) * 4
            iq.copyInto(tile, pos, at, at + 4)
            seen++
            if (++sub == 64 && bins < energy.size) {
                energy[bins] = pSum / 64
                background[bins] = noiseSum / 64
                bins++
                sub = 0
                pSum = 0.0
                noiseSum = 0.0
            }
            if (seen % 2048 == 0) retain(seen - 2048, 2048)
        }
    }

    /** Window centers are on the original IQ clock. Reuse the burst thresholds and plots in ms. */
    fun wide(p: FloatArray, g: FloatArray, count: Int, step: Double, obw: Double): SignalFeatures {
        for (i in 0 until min(5000, (count * step).toInt())) {
            val k = (i / step).toInt().coerceIn(0, count - 1)
            energy[i] = p[k].toDouble()
            background[i] = g[k].toDouble()
            bins++
        }
        val f = finish()
        // The overview already carries full-box energy. Provide the corresponding envelope excerpt.
        val start = f.power?.markers?.firstOrNull() ?: 0.0
        val a = ((start + clockDelayMs) / step).toInt().coerceIn(0, count)
        val n = minOf(count - a, 64)
        val peak = (0 until bins).maxOfOrNull { energy[it] } ?: 0.0
        val envelope =
            if (count > 0)
                SignalPlot(
                    -clockDelayMs,
                    step,
                    FloatArray(count) { db(p[it] / max(peak, 1e-16)).toFloat() },
                    "dB",
                )
            else null
        val excerpt =
            if (n > 0 && f.count > 0)
                SignalPlot(
                    a * step - clockDelayMs,
                    step,
                    FloatArray(n) { db(p[a + it] / max(peak, 1e-16)).toFloat() },
                    "dB",
                )
            else null
        return f.copy(
            occupiedHz = obw.takeIf { it > 0 },
            excerpt = excerpt,
            selectedStartMs = excerpt?.startMs,
            selectedWidthMs = excerpt?.let { max(1, n - 1) * step },
            envelope = envelope,
            analysisIq = null,
        )
    }

    private fun retain(first: Int, count: Int) {
        if (count < 128) return
        val lo = first / 64
        val hi = minOf((first + count) / 64, bins)
        if (hi <= lo) return
        var p = 0.0
        var noise = 0.0
        for (k in lo until hi) {
            p += energy[k]
            noise += background[k]
        }
        // If the residual band is too small, its power is a poor ranking signal. Retain
        // strong tiles first; score them against the resolved segment floor at finalization.
        val score = if (noiseModel.weakGuard) p / (hi - lo) else p / max(noise, 1e-13 * (hi - lo))
        // Keep independent short-burst opportunities even when EOF arrives before 500 ms.
        // Long observations compete for the same twenty fixed buffers on later passes.
        val dest = best[(first / 4096) % best.size]
        if (score > dest.score) {
            tile.copyInto(dest.iq, 0, 0, count * 4)
            dest.first = first
            dest.count = count
            dest.score = score
        }
    }

    private data class Burst(val start: Int, val end: Int, val complete: Boolean)

    fun finish(): SignalFeatures {
        if (seen % 2048 != 0) retain(seen - seen % 2048, seen % 2048)
        // Do not use filter startup as the quiet/noise floor, especially in short observations.
        val warm = ceil(2 * clockDelayMs).toInt().coerceIn(1, max(1, bins))
        val validStart = min(warm, bins)
        val floor = energy.copyOfRange(validStart, bins).apply { sort() }.q(.20)
        val measuredGuard = background.copyOfRange(validStart, bins).apply { sort() }.q(.50)
        val guard = noiseModel.resolvedFloor(floor, measuredGuard)
        if (noiseModel.weakGuard) {
            // A narrow residual may be contaminated by signal edges; use the same resolved
            // floor for the burst gate, tile ranking and the frozen frequency noise mask.
            for (k in 0 until bins) background[k] = guard
            for (e in best) {
                if (e.count == 0) continue
                val from = max(validStart, e.first / 64)
                val to = min(bins, (e.first + e.count) / 64)
                e.score =
                    if (to > from)
                        (from until to).sumOf { energy[it] } / ((to - from) * max(guard, 1e-13))
                    else 0.0
            }
        }
        val threshold = max(1e-12, min(floor * 2.8, max(guard * 3.5, 1e-12)))
        val bursts = mutableListOf<Burst>()
        var start = -1
        var high = 0
        var low = 0
        val onset = noiseModel.onsetBins
        // Exclude FIR startup from both edges and the carrier decision.
        for (k in warm until bins) {
            val on = energy[k] > max(threshold, background[k] * 2.3)
            val off = energy[k] < max(threshold * .75, background[k] * 1.65)
            high = if (on) high + 1 else 0
            low = if (off) low + 1 else 0
            if (start < 0 && high >= onset) start = k - onset + 1
            if (start >= 0 && low >= 2) {
                if (k - 1 - start >= 2) bursts += Burst(start, k - 1, start > warm)
                start = -1
            }
        }
        if (start >= 0) bursts += Burst(start, bins, false)
        val starts = bursts.filter { it.start > warm }
        val intervals = starts.zipWithNext { a, b -> (b.start - a.start).toDouble() }
        val coarseSpacing = intervals.takeIf { it.isNotEmpty() }?.median()
        val mad = coarseSpacing?.let { m -> intervals.map { abs(it - m) }.median() }
        val repeating =
            coarseSpacing != null &&
                intervals.size >= 2 &&
                intervals.count { abs(it - coarseSpacing) <= max(2.0, coarseSpacing * .08) } >=
                    ceil(intervals.size * .80)
        val spacing =
            if (repeating && intervals.size >= 4) {
                val span = min(10, intervals.size)
                intervals
                    .windowed(span)
                    .filter { run ->
                        run.all { abs(it - coarseSpacing!!) < max(2.0, coarseSpacing * .08) }
                    }
                    .map { it.average() }
                    .takeIf { it.isNotEmpty() }
                    ?.median() ?: coarseSpacing
            } else coarseSpacing
        val widths = bursts.filter { it.complete }.map { (it.end - it.start).toDouble() }
        val candidates =
            best
                .filter { it.count >= 128 && it.score > 2.5 }
                .mapNotNull { e ->
                    // Trim tile edges or incomplete pulses to carrier-on bins.
                    val b =
                        bursts.maxByOrNull {
                            min(it.end * 64, e.first + e.count) - max(it.start * 64, e.first)
                        } ?: return@mapNotNull null
                    val from = max(0, b.start * 64 - e.first)
                    val to = min(e.count, b.end * 64 - e.first)
                    if (to - from < 128) null else Triple(e, b, from until to)
                }
        val fits = candidates.map { (e, _, r) -> fit(e.iq, r) }
        val pick =
            candidates.indices.maxByOrNull { i ->
                val (e, _, r) = candidates[i]
                (if (fits[i].binary) 1000.0 else 0.0) + min(50.0, e.score) + r.count() / 2048.0
            }
        val chosen = pick?.let { candidates[it] }
        val f = pick?.let { fits[it] }
        val continuous = bursts.size == 1 && bursts[0].end - bursts[0].start >= .90 * (bins - warm)
        val binary =
            (!continuous || fits.count { it.clock != null } >= min(2, fits.size)) &&
                f?.binary == true &&
                (fits.size == 1 || fits.count { it.binary } >= min(2, fits.size))
        val byBurst =
            if (binary) candidates.indices.groupBy { candidates[it].second.start } else emptyMap()
        val rates =
            byBurst.values.mapNotNull { group ->
                val measured = group.mapNotNull { fits[it].takeIf { f -> f.binary }?.clock }
                val m = measured.takeIf { it.isNotEmpty() }?.median() ?: return@mapNotNull null
                m.takeIf { measured.all { value -> abs(value - m) < m * .045 } }
            }
        val baud =
            rates
                .takeIf { it.isNotEmpty() && (byBurst.size == 1 || it.size >= 2) }
                ?.median()
                ?.takeIf { middle ->
                    rates.count { abs(it - middle) < middle * .045 } >= ceil(rates.size * .80)
                }

        val powerSpread =
            if (continuous) energy.copyOfRange(warm, bins).apply { sort() } else doubleArrayOf()
        val flatPower = powerSpread.isNotEmpty() && powerSpread.q(.10) > .75 * powerSpread.q(.90)
        val family =
            when {
                bursts.isEmpty() -> "No signal observed"
                binary && repeating -> "repeating two-level FSK-like bursts"
                binary && continuous -> "two-level FSK-like signal"
                binary -> "two-level FSK-like bursts"
                continuous && flatPower && fits.isNotEmpty() && fits.all { it.steady } ->
                    "steady carrier"
                continuous &&
                    (f?.varying == true || powerSpread.q(.10) < .5 * powerSpread.q(.90)) ->
                    "signal with varying amplitude"
                continuous -> "continuous signal"
                repeating -> "repeating bursts"
                else -> "bursty signal"
            }
        val startCorrection = -clockDelayMs
        val chosenIndex = starts.indexOf(chosen?.second)
        val firstShown = (chosenIndex - 1).coerceIn(0, max(0, starts.size - 4))
        val windowStart =
            if (starts.size >= 4) max(warm, starts[firstShown].start - 8) else min(warm, bins)
        val windowEnd = if (starts.size >= 4) min(bins, starts[firstShown + 3].end + 8) else bins
        val step = max(1, ceil((windowEnd - windowStart) / 540.0).toInt())
        val ref = (0 until bins).maxOfOrNull { energy[it] } ?: 1.0
        val markers =
            starts
                .filter { it.start in windowStart until windowEnd }
                .map { it.start + startCorrection }
        val power =
            if (windowEnd > windowStart)
                SignalPlot(
                    windowStart + startCorrection,
                    step.toDouble(),
                    FloatArray((windowEnd - windowStart + step - 1) / step) { i ->
                        val k = windowStart + step * i
                        db(
                                energy.sliceArray(k until min(windowEnd, k + step)).max() /
                                    max(ref, 1e-16)
                            )
                            .toFloat()
                    },
                    "dB",
                    markers,
                )
            else null
        val excerpt =
            if (chosen != null && f != null) {
                val (e, _, r) = chosen
                val length = min(512, r.count())
                val v =
                    if (binary) f.frequency.copyOf(length)
                    else
                        FloatArray(length) { i ->
                            val j = 4 * (r.first + i)
                            db((e.iq[j] * e.iq[j] + e.iq[j + 1] * e.iq[j + 1]) / max(ref, 1e-16))
                                .toFloat()
                        }
                SignalPlot(
                    (e.first + r.first) / 64.0 + startCorrection,
                    1.0 / 64,
                    v,
                    if (binary) "kHz" else "dB",
                )
            } else null
        val envelope =
            envelopePower
                ?.takeIf { seen > 0 }
                ?.let { samples ->
                    SignalPlot(
                        startCorrection,
                        1.0 / 64,
                        FloatArray(minOf(seen, samples.size)) {
                            db(samples[it] / max(ref, 1e-16)).toFloat()
                        },
                        "dB",
                    )
                }
        return SignalFeatures(
            family,
            bursts.size,
            widths.takeIf { it.isNotEmpty() }?.median(),
            spacing,
            mad,
            repeating,
            f?.low?.takeIf { binary },
            f?.high?.takeIf { binary },
            baud,
            chosen?.let { occupied(it.first.iq, it.third, edgeHz) },
            power,
            excerpt,
            chosen?.second?.start?.plus(startCorrection),
            chosen?.second?.let { (it.end - it.start).toDouble() },
            markers.size,
            envelope,
            analysisIq?.let {
                FrozenSignalIq(it, minOf(seen, it.size / 2), startCorrection, edgeHz, guard)
            },
        )
    }

    private data class Fit(
        val binary: Boolean,
        val low: Double,
        val high: Double,
        val steady: Boolean,
        val varying: Boolean,
        val clock: Double?,
        val frequency: FloatArray,
    )

    private fun fit(iq: FloatArray, range: IntRange): Fit {
        val n = range.count()
        val freq = DoubleArray(n) { Double.NaN }
        val p =
            DoubleArray(n) { k ->
                val j = 4 * (range.first + k)
                (iq[j] * iq[j] + iq[j + 1] * iq[j + 1]).toDouble()
            }
        val ps = p.sortedArray()
        val ok = ps.q(.50) * .12
        var x = 0.0
        var y = 0.0
        val rx = DoubleArray(5)
        val ry = DoubleArray(5)
        var valid = 0
        for (k in 1 until n) {
            val j = (k + range.first) * 4
            val u = (iq[j] * iq[j - 4] + iq[j + 1] * iq[j - 3]).toDouble()
            val v = (iq[j + 1] * iq[j - 4] - iq[j] * iq[j - 3]).toDouble()
            val slot = k % 5
            x += u - rx[slot]
            y += v - ry[slot]
            rx[slot] = u
            ry[slot] = v
            valid = if (p[k] >= ok && p[k] > 1e-14) valid + 1 else 0
            if (valid >= 5) freq[k - 2] = atan2(y, x) * 64000 / (2 * PI)
        }
        val ordered = freq.filter { it.isFinite() }.sorted().toDoubleArray()
        var lo = ordered.q(.20)
        var hi = ordered.q(.80)
        repeat(5) {
            val mid = (lo + hi) * .5
            val cut = ordered.indexOfFirst { it >= mid }
            if (cut > 0 && cut < ordered.size) {
                lo = ordered[cut / 2]
                hi = ordered[(cut + ordered.size) / 2]
            }
        }
        val center = (hi + lo) * .5
        val flatLow = ArrayList<Double>()
        val flatHigh = ArrayList<Double>()
        var run = 0
        var prior = 0
        for (k in freq.indices) {
            val side = if (!freq[k].isFinite()) 0 else if (freq[k] > center) 1 else -1
            run = if (side == prior && side != 0) run + 1 else 1
            prior = side
            if (run >= 13 && side != 0) (if (side > 0) flatHigh else flatLow).add(freq[k - 6])
        }
        if (flatLow.size >= 12 && flatHigh.size >= 12) {
            lo = flatLow.median()
            hi = flatHigh.median()
        }
        val sep = hi - lo
        val residual =
            (flatLow.map { abs(it - lo) } + flatHigh.map { abs(it - hi) }).sorted().toDoubleArray()
        val central = ordered.count { abs(it - (hi + lo) * .5) < sep * .15 }
        val activeLevels =
            ordered.size >= n * .72 &&
                sep > 300 &&
                abs((hi + lo) * .5) < 5500 &&
                flatLow.size >= 12 &&
                flatHigh.size >= 12 &&
                residual.q(.50) < sep * .15 &&
                central < ordered.size * .29
        val varying = ps.q(.10) < ps.q(.90) * .085
        val crossings = mutableListOf<Double>()
        val mid = (lo + hi) * .5
        // Reject amplitude beating and isolated frequency changes. Frequency switches
        // must occur while carrier power is present.
        if (activeLevels && !varying) {
            var state = 0
            var crossing = Double.NaN
            for (k in 1 until n) {
                val a = freq[k - 1] - mid
                val b = freq[k] - mid
                if (!a.isFinite() || !b.isFinite()) {
                    state = 0
                    continue
                }
                if (a * b < 0) crossing = k - 1 + abs(a) / (abs(a) + abs(b))
                val side =
                    when {
                        b > sep * .17 -> 1
                        b < -sep * .17 -> -1
                        else -> 0
                    }
                if (side != 0 && side != state) {
                    if (state != 0 && crossing.isFinite()) crossings += crossing
                    state = side
                }
            }
        }
        val binary = activeLevels && !varying && crossings.size >= 7
        return Fit(
            binary,
            lo,
            hi,
            ordered.isNotEmpty() &&
                ordered.q(.90) - ordered.q(.10) < 180 &&
                ps.q(.10) > .65 * ps.q(.90),
            varying,
            if (binary) recoveredRate(crossings) else null,
            FloatArray(n) { (freq[it] / 1000).toFloat() },
        )
    }

    // Recover a fundamental from transition times, independently of frequency separation.
    // Require clock-phase agreement and actual one-symbol runs to reject harmonics.
    private fun recoveredRate(c: List<Double>): Double? {
        if (c.size < 10) return null
        val runs = c.zipWithNext { a, b -> b - a }.filter { it >= 3.5 }.sorted().toDoubleArray()
        if (runs.size < 9) return null
        val seed = runs.q(.25)
        var score = 0.0
        var period = 0.0
        for (i in 0..128) {
            val t = seed * (.72 + i * .0045)
            val singles = runs.count { abs(it / t - 1) < .16 }
            if (singles < runs.size * .12) continue
            var x = 0.0
            var y = 0.0
            for (k in c) {
                val a = 2 * PI * k / t
                x += cos(a)
                y += sin(a)
            }
            val v = hypot(x, y) / c.size
            if (v > score) {
                score = v
                period = t
            }
        }
        if (score <= .60) return null
        var refined = period
        for (i in -12..12) {
            val t = period * (1 + i * .00035)
            var x = 0.0
            var y = 0.0
            for (k in c) {
                val a = 2 * PI * k / t
                x += cos(a)
                y += sin(a)
            }
            val v = hypot(x, y) / c.size
            if (v > score) {
                score = v
                refined = t
            }
        }
        return 64000 / refined
    }

    // Mean Hann periodogram in a carrier-on excerpt, subtract guard-band median
    // noise density, equal-tail 99% OBW. Discard estimates truncated at either edge.
    private fun occupied(iq: FloatArray, r: IntRange, edge: Double): Double? {
        val n = 128
        if (r.count() < n) return null
        val spec = DoubleArray(n)
        for (start in r.first..r.last - n + 1 step n) {
            for (k in 0 until n) {
                var x = 0.0
                var y = 0.0
                for (j in 0 until n) {
                    val w = HANN[j]
                    val u = iq[4 * (start + j) + 2] * w
                    val v = iq[4 * (start + j) + 3] * w
                    val at = k * j and 127
                    x += u * COS[at] + v * SIN[at]
                    y += v * COS[at] - u * SIN[at]
                }
                spec[(k + 64) % 128] += x * x + y * y
            }
        }
        val noise =
            spec.filterIndexed { i, _ -> abs(i - 64) in 28..39 }.sorted().toDoubleArray().q(.5)
        val lim = min(44, (edge / 500).toInt())
        if (lim < 4) return null
        val p = DoubleArray(2 * lim + 1) { max(0.0, spec[64 - lim + it] - noise * 1.5) }
        val total = p.sum()
        if (total <= 0 || p.max() < noise * 5) return null
        fun boundary(back: Boolean): Int {
            var sum = 0.0
            for (k in p.indices) {
                val i = if (back) p.lastIndex - k else k
                sum += p[i]
                if (sum >= total * .005) return i
            }
            return 0
        }
        val a = boundary(false)
        val b = boundary(true)
        return if (a <= 1 || b >= p.lastIndex - 1) null else (b - a + 1) * 500.0
    }

    companion object {
        private val COS = DoubleArray(128) { cos(2 * PI * it / 128) }
        private val SIN = DoubleArray(128) { sin(2 * PI * it / 128) }
        private val HANN = DoubleArray(128) { .5 - .5 * cos(2 * PI * it / 127) }
    }
}
