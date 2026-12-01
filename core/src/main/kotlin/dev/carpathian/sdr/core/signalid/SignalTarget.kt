package dev.carpathian.sdr.core.signalid

import dev.carpathian.sdr.core.FrequencyProjection
import dev.carpathian.sdr.core.FrequencyViewport
import dev.carpathian.sdr.core.RfInterval
import kotlin.math.*

/** Independent full width in Hz. The original IQ span never follows display zoom. */
object TargetWidths {
    const val MIN = 2500
    const val MAX = 2_000_000

    fun fallback(hz: Long, span: Int): Int =
        when {
            abs(hz - 1090000000L) <= 6000 -> 2_000_000
            hz == 161975000L || hz == 162025000L -> 25000
            hz in 87500000L..108000000L -> 200000
            else -> 15000
        }.coerceAtMost(min(span, MAX))
}

data class TargetPeak(
    val apex: Long,
    val center: Long,
    val db: Float,
    val width: Int?,
    val seen: Long,
)

class TargetSpectrum(private val center: Long, private val rate: Int, private val span: Int) {
    companion object {
        const val EXPIRY_MS = 1400L
        private const val RADIUS_BINS = 5
    }

    var binHz = 0.0
        private set

    private var average = emptyList<TargetPeak>()
    private val held = mutableListOf<TargetPeak>()
    private var order = emptyList<Long>()
    private var lastRaw = -100L

    private fun scan(bins: FloatArray, now: Long, margin: Float): List<TargetPeak> {
        val n = bins.size
        if (n < 12) return emptyList()
        binHz = rate.toDouble() / n
        val left = ceil((rate - span) * .5 / binHz).toInt().coerceAtLeast(0)
        val right = (n - 1 - left).coerceAtLeast(left)
        fun hz(i: Double) = (center + (i - n * .5) * binHz).roundToLong()
        val local = ArrayList<Int>()
        var i = max(left + 1, 1)
        while (i < right) {
            val start = i
            val value = bins[i]
            while (i < right && bins[i + 1] == value) i++
            if (value.isFinite() && i < right && value > bins[start - 1] && value > bins[i + 1]) {
                val a = (max(left, start - 20) until start).minOf { bins[it] }
                val b = (i + 1..min(right, i + 20)).minOf { bins[it] }
                if (value - max(a, b) >= 6f) {
                    // A deep notch on each side alone is insufficient in a noisy FFT.
                    var usable = 0
                    var below = 0
                    for (j in max(left, start - 20)..min(right, i + 20)) {
                        if (j in start..i || !bins[j].isFinite()) continue
                        usable++
                        if (bins[j] <= value - margin) below++
                    }
                    if (usable > 0 && below * 2 >= usable) local += (i + start) / 2
                }
            }
            i++
        }
        val result = ArrayList<TargetPeak>()
        var k = 0
        while (k < local.size) {
            val first = local[k]
            val next = local.getOrNull(k + 1)
            val grouped =
                next != null &&
                    next - first in 2..10 &&
                    abs(bins[first] - bins[next]) <= 3 &&
                    (first..next).minOf { bins[it] } >= min(bins[first], bins[next]) - 7
            val last = if (grouped) next!! else first
            val peak = if (bins[first] >= bins[last]) first else last
            val threshold = bins[peak] - 10f
            fun valley(a: Int, b: Int) = (a..b).minBy { bins[it] }
            val l = if (k > 0) valley(local[k - 1], first) else left
            val ri = k + if (grouped) 2 else 1
            val r = if (ri < local.size) valley(last, local[ri]) else right
            fun edge(start: Int, limit: Int, direction: Int): Double? {
                var j = start
                while (j != limit && bins[j].isFinite() && bins[j] > threshold) j += direction
                if (!bins[j].isFinite() || bins[j] > threshold || j == start) return null
                val inner = j - direction
                return inner +
                    direction * ((bins[inner] - threshold) / (bins[inner] - bins[j])).toDouble()
            }
            val lo = edge(first, l, -1)
            val hi = edge(last, r, 1)
            val width =
                if (lo != null && hi != null)
                    ((hi - lo) * binHz).roundToInt().takeIf { it >= binHz }
                else null
            val mid = if (lo != null && hi != null) hz((lo + hi) * .5) else hz((first + last) * .5)
            result += TargetPeak(hz(peak.toDouble()), mid, bins[peak], width, now)
            k = ri
        }
        return result
    }

    fun update(avg: FloatArray, raw: FloatArray, now: Long) {
        if (now - lastRaw < 65) return
        lastRaw = now
        average = scan(avg, now, 6f)
        held.removeAll { now - it.seen > EXPIRY_MS }
        for (p in scan(raw, now, 10f).sortedByDescending { it.db }.take(48)) {
            val at = held.indexOfFirst { abs(it.apex - p.apex) <= 2 * binHz }
            if (at < 0) held += p else if (p.db >= held[at].db - .5f) held[at] = p
        }
        if (held.size > 96) {
            held.sortByDescending { it.db }
            held.subList(96, held.size).clear()
        }
    }

    private fun current(now: Long): List<TargetPeak> {
        val a = average.filter { now - it.seen <= EXPIRY_MS }.toMutableList()
        for (p in held) if (now - p.seen <= EXPIRY_MS) {
            val i = a.indexOfFirst { abs(it.apex - p.apex) <= 2 * binHz }
            if (i < 0) a += p else if (p.db > a[i].db + 6) a[i] = p
        }
        return a
    }

    fun snap(hz: Long, now: Long, projection: FrequencyProjection): TargetPeak? =
        current(now)
            .filter { visible(it, projection) && abs(it.apex - hz) <= RADIUS_BINS * binHz }
            .minWithOrNull(
                compareBy<TargetPeak> { abs(it.apex - hz) }
                    .thenByDescending { it.db }
                    .thenBy { it.apex }
            )

    private fun visible(p: TargetPeak, projection: FrequencyProjection) =
        p.apex.toDouble() in projection.visible.lowHz..projection.visible.highHz

    fun chips(now: Long, projection: FrequencyProjection): List<TargetPeak> {
        val available = current(now).filter { visible(it, projection) }.toMutableList()
        val stable = mutableListOf<TargetPeak>()
        for (hz in order) {
            val p = available.minByOrNull { abs(it.apex - hz) } ?: break
            if (abs(p.apex - hz) <= 2 * binHz) {
                stable += p
                available.remove(p)
            }
        }
        stable += available.sortedWith(compareByDescending<TargetPeak> { it.db }.thenBy { it.apex })
        for (i in 1 until stable.size) {
            var j = i
            while (j > 0 && stable[j].db > stable[j - 1].db + 2f) {
                val p = stable[j]
                stable[j] = stable[j - 1]
                stable[j - 1] = p
                j--
            }
        }
        return stable.take(6).also { order = it.map { p -> p.apex } }
    }
}

/** A single pre-event frame maps both touch positions; never multiply by a global zoom scale. */
fun targetFineDragHz(projection: FrequencyProjection, previousX: Double, currentX: Double): Double =
    (projection.frequencyAt(currentX) - projection.frequencyAt(previousX)) * .05

/** Normalized screen coordinates. The actual RF edges may be outside a linear viewport. */
data class TargetOverlay(
    val shadeLeft: Double,
    val shadeRight: Double,
    val leftEdge: Double?,
    val marker: Double?,
    val rightEdge: Double?,
)

data class SignalTarget(
    val source: Long,
    val rate: Int,
    val span: Int,
    val selected: Long,
    val width: Int,
    val view: FrequencyViewport,
    val manualWidth: Int? = null,
    val snapOn: Boolean = true,
    val measured: Int? = null,
) {
    companion object {
        fun start(
            source: Long,
            rate: Int,
            span: Int,
            hz: Long,
            prior: FrequencyViewport,
        ): SignalTarget {
            val width = TargetWidths.fallback(hz, span)
            return SignalTarget(source, rate, span, source, width, prior)
                .place(hz)
                .zoom(max(prior.zoom, 4f))
        }
    }

    val manual: Boolean
        get() = manualWidth != null

    private fun bound(hz: Long) = hz.coerceIn(source - span / 2L, source + span / 2L)

    fun maximumWidthAt(hz: Long): Int =
        (span - 2 * abs(hz - source)).coerceIn(0L, TargetWidths.MAX.toLong()).toInt()

    private fun follow(hz: Long, zoom: Float, recenter: Boolean): FrequencyViewport {
        val x = .5f + (hz - source).toFloat() / rate
        val half = .5f / zoom
        val c = if (recenter) x else view.center.coerceIn(x - half * .85f, x + half * .85f)
        return FrequencyViewport(zoom, c.coerceIn(half, 1f - half))
    }

    /** The picker always follows its target within its own legal linear viewport. */
    fun displayViewport(): FrequencyViewport = follow(selected, view.zoom, false)

    fun projection(): FrequencyProjection =
        FrequencyProjection.linear(source, rate, displayViewport())

    fun overlay(projection: FrequencyProjection): TargetOverlay? {
        val leftHz = selected - width / 2.0
        val rightHz = selected + width / 2.0
        val visible = RfInterval(leftHz, rightHz).intersect(projection.visible) ?: return null
        return TargetOverlay(
            requireNotNull(projection.screenAt(visible.lowHz)),
            requireNotNull(projection.screenAt(visible.highHz)),
            projection.screenAt(leftHz),
            projection.screenAt(selected.toDouble()),
            projection.screenAt(rightHz),
        )
    }

    fun place(hz: Long): SignalTarget {
        val h = bound(hz)
        return copy(selected = h, measured = null, view = follow(h, view.zoom, false))
            .setWidth(manualWidth)
    }

    fun nudge(delta: Long) = place(selected + delta)

    fun drag(previousX: Double, currentX: Double) =
        place(selected + targetFineDragHz(projection(), previousX, currentX).roundToLong())

    fun zoom(z: Float): SignalTarget = copy(view = follow(selected, z.coerceIn(1f, 16f), true))

    fun withPeak(p: TargetPeak): SignalTarget {
        val h = bound(p.center)
        return copy(selected = h, measured = p.width, view = follow(h, view.zoom, false))
            .setWidth(manualWidth)
    }

    fun setWidth(value: Int?): SignalTarget {
        val requested = value?.coerceIn(TargetWidths.MIN, TargetWidths.MAX)
        val full = requested ?: measured ?: TargetWidths.fallback(selected, span)
        return copy(
            width = full.coerceAtLeast(TargetWidths.MIN).coerceAtMost(maximumWidthAt(selected)),
            manualWidth = requested,
        )
    }

    val sliderPosition: Float
        get() {
            val limit = maximumWidthAt(selected)
            if (limit <= TargetWidths.MIN) return 0f
            return (ln(width.coerceIn(TargetWidths.MIN, limit).toDouble() / TargetWidths.MIN) /
                    ln(limit.toDouble() / TargetWidths.MIN))
                .toFloat()
                .coerceIn(0f, 1f)
        }

    fun slide(position: Float): SignalTarget {
        val limit = maximumWidthAt(selected)
        if (limit <= TargetWidths.MIN || !position.isFinite()) return this
        val value =
            TargetWidths.MIN *
                (limit.toDouble() / TargetWidths.MIN).pow(position.coerceIn(0f, 1f).toDouble())
        return setWidth(value.roundToInt())
    }
}
