package dev.carpathian.sdr.core

import kotlin.math.abs
import kotlin.math.max

/** Original, immutable FFT measurements for a tap; never interpolated spectrum or palette data. */
class SignalPeakFrame private constructor(
    private val capture: RfInterval,
    private val count: Int,
    private val levelAt: (Int) -> Float,
) {
    constructor(capture: RfInterval, bins: FloatArray) : this(capture, bins.size, { bins[it] })

    constructor(row: WaterfallRow) : this(row.span.capture, row.bins.count, row.bins::levelAt)

    /** Nearest credible native peak in screen pixels, including across a projection seam. */
    fun nearest(
        projection: FrequencyProjection,
        x: Float,
        width: Int,
        radiusPx: Float,
        tuningRange: LongRange,
    ): Double? {
        if (
            count < 3 ||
                capture.widthHz <= 0 ||
                width <= 0 ||
                !x.isFinite() ||
                !radiusPx.isFinite() ||
                radiusPx <= 0 ||
                x !in 0f..width.toFloat() ||
                tuningRange.isEmpty()
        )
            return null
        val tapped = projection.frequencyAtPixel(x.toDouble(), width.toDouble())
        // A blank area of a historical row has no measured signal to choose.
        if (tapped !in capture.lowHz..<capture.highHz) return null
        val search =
            RfInterval(
                projection.frequencyAtPixel((x - radiusPx).toDouble(), width.toDouble()),
                projection.frequencyAtPixel((x + radiusPx).toDouble(), width.toDouble()),
            )
                .intersect(capture)
                ?.intersect(RfInterval(tuningRange.first.toDouble(), tuningRange.last.toDouble()))
                ?: return null

        // Robust noise gate: a flat or randomly fluctuating floor is not a signal. The MAD
        // increases the threshold for noisy single FFTs without depending on the display scale.
        val finite = FloatArray(count)
        var n = 0
        for (i in 0 until count) {
            val value = levelAt(i)
            if (value.isFinite()) finite[n++] = value
        }
        if (n < 3) return null
        finite.sort(0, n)
        fun median() = (finite[(n - 1) / 2].toDouble() + finite[n / 2]) * .5
        val floor = median()
        for (i in 0 until n) finite[i] = abs(finite[i] - floor).toFloat()
        finite.sort(0, n)
        val minimum = floor + max(8.0, 4.5 * median())

        // Require a real local maximum and a >=6 dB descent on both sides before encountering
        // a higher peak or a gap. This handles broad signals without a fixed bin-width limit.
        fun descends(start: Int, direction: Int, peak: Float): Boolean {
            var j = start
            while (j in 0 until count) {
                val db = levelAt(j)
                if (!db.isFinite() || db > peak) return false
                if (peak - db >= 6f) return true
                j += direction
            }
            return false
        }

        var bestHz: Double? = null
        var bestDistance = Double.POSITIVE_INFINITY
        var bestDb = Float.NEGATIVE_INFINITY
        var i = 1
        while (i < count - 1) {
            val start = i
            val db = levelAt(i)
            while (i < count - 1 && levelAt(i + 1) == db) i++
            val end = i++
            if (!db.isFinite() || db < minimum || end == count - 1) continue
            val before = levelAt(start - 1)
            val after = levelAt(end + 1)
            if (!before.isFinite() || !after.isFinite() || before >= db || after >= db) continue

            // A flat-topped peak is one signal, at the middle of its measured plateau.
            val hz = capture.lowHz + (start + end) * .5 * capture.widthHz / count
            if (hz !in search.lowHz..search.highHz) continue
            val pixel = projection.pixelAt(hz, width.toDouble()) ?: continue
            val distance = abs(pixel - x)
            if (
                distance > radiusPx ||
                    distance > bestDistance ||
                    (distance == bestDistance && db <= bestDb)
            )
                continue
            if (!descends(start - 1, -1, db) || !descends(end + 1, 1, db)) continue
            bestHz = hz
            bestDistance = distance
            bestDb = db
        }
        return bestHz
    }
}
