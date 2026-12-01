package dev.carpathian.sdr.core.signalid

import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.pow

/** A range on the sealed observation's time axis, in milliseconds. */
data class SignalTimeRange(val startMs: Double, val endMs: Double) {
    val widthMs: Double
        get() = endMs - startMs

    fun fitted(bounds: SignalTimeRange, minimum: Double): SignalTimeRange {
        val width = widthMs.coerceIn(minimum.coerceIn(0.0, bounds.widthMs), bounds.widthMs)
        val start = startMs.coerceIn(bounds.startMs, maxOf(bounds.startMs, bounds.endMs - width))
        return SignalTimeRange(start, start + width)
    }

    fun move(deltaMs: Double, bounds: SignalTimeRange): SignalTimeRange {
        val width = minOf(widthMs, bounds.widthMs)
        val start =
            (startMs + deltaMs).coerceIn(
                bounds.startMs,
                maxOf(bounds.startMs, bounds.endMs - width),
            )
        return SignalTimeRange(start, minOf(bounds.endMs, start + width))
    }

    fun resizeStart(deltaMs: Double, bounds: SignalTimeRange, minimum: Double) =
        copy(
            startMs =
                (startMs + deltaMs).coerceIn(bounds.startMs, maxOf(bounds.startMs, endMs - minimum))
        )

    fun resizeEnd(deltaMs: Double, bounds: SignalTimeRange, minimum: Double) =
        copy(
            endMs = (endMs + deltaMs).coerceIn(minOf(bounds.endMs, startMs + minimum), bounds.endMs)
        )
}

/**
 * Crop the regular frozen power grid. For large ranges preserve both extrema of each bucket and
 * their actual sample times, keeping display work bounded without inventing samples.
 */
fun SignalPlot.envelopeDetail(range: SignalTimeRange, maxPoints: Int = 1024): SignalPlot? {
    if (values.isEmpty() || stepMs <= 0 || range.endMs < startMs || range.startMs > endMs)
        return null
    require(maxPoints >= 4)
    val first = ceil((range.startMs - startMs) / stepMs - 1e-9).toInt().coerceAtLeast(0)
    val last = floor((range.endMs - startMs) / stepMs + 1e-9).toInt().coerceAtMost(values.lastIndex)
    if (first > last) return null
    val count = last - first + 1
    if (count <= maxPoints)
        return SignalPlot(timeAt(first), stepMs, values.copyOfRange(first, last + 1), unit)

    val offsets = IntArray(maxPoints)
    val output = FloatArray(maxPoints)
    var used = 0
    fun add(index: Int) {
        if (used > 0 && offsets[used - 1] == index - first) return
        offsets[used] = index - first
        output[used++] = values[index]
    }
    add(first)
    // Frequency plots can contain invalid samples. Never interpolate across a masked gap.
    val buckets = (maxPoints - 2) / 2
    val stride = (count + buckets - 1) / buckets
    for (start in first..last step stride) {
        var lo = -1
        var hi = -1
        var gap = -1
        for (i in start..minOf(last, start + stride - 1)) {
            if (!values[i].isFinite()) {
                if (gap < 0) gap = i
            } else {
                if (lo < 0 || values[i] < values[lo]) lo = i
                if (hi < 0 || values[i] > values[hi]) hi = i
            }
        }
        // A bucket containing a gap can contain several distinct runs. Draw only the gap
        // (rather than connecting unrelated extrema across a noise-only interval).
        if (gap >= 0) add(gap)
        else if (lo >= 0) {
            add(minOf(lo, hi))
            add(maxOf(lo, hi))
        }
    }
    add(last)
    return SignalPlot(
        timeAt(first),
        stepMs,
        output.copyOf(used),
        unit,
        sampleOffsets = offsets.copyOf(used),
    )
}

/** Convert relative dB power to a linear ratio without changing the original clock. */
fun SignalPlot.linearPower(): SignalPlot =
    copy(
        values = FloatArray(values.size) { 10.0.pow(values[it] / 10.0).toFloat() },
        unit = "relative power",
    )

/** Robust limits from uniformly spaced measured samples, not extrema-biased display points. */
fun SignalPlot.robustLimits(range: SignalTimeRange, linear: Boolean): Pair<Float, Float>? {
    if (values.isEmpty() || stepMs <= 0) return null
    val first = ceil((range.startMs - startMs) / stepMs - 1e-9).toInt().coerceAtLeast(0)
    val last = floor((range.endMs - startMs) / stepMs + 1e-9).toInt().coerceAtMost(values.lastIndex)
    if (first > last) return null
    // Ignore a small fraction at either edge only when enough measurements remain. A fixed
    // duration would erase the body of short bursts. Full scale always includes every edge.
    val count = last - first + 1
    val trim = if (count >= 64) count / 20 else 0
    val stride = ((count - 2 * trim + 4095) / 4096).coerceAtLeast(1)
    val ordered =
        (first + trim..last - trim step stride).map { values[it] }.filter { it.isFinite() }.sorted()
    if (ordered.isEmpty()) return null
    var lo = ordered[((ordered.size - 1) * .01).toInt()]
    var hi = ordered[((ordered.size - 1) * .99).toInt()]
    if (hi - lo < 3f) {
        val middle = (lo + hi) / 2
        lo = middle - 1.5f
        hi = middle + 1.5f
    }
    return if (linear) 10.0.pow(lo / 10.0).toFloat() to 10.0.pow(hi / 10.0).toFloat() else lo to hi
}
