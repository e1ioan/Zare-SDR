package dev.carpathian.sdr.core

import kotlin.math.ceil
import kotlin.math.floor

/** Reusable RF-to-bin ranges for all rows with the same capture span. */
class ProjectedBinRanges(
    projection: FrequencyProjection,
    capture: RfInterval,
    count: Int,
    val width: Int,
) {
    private val starts = IntArray(width)
    private val ends = IntArray(width)
    private val mix = FloatArray(width)

    init {
        require(count > 0 && width > 0 && capture.widthHz > 0)
        val scale = count / capture.widthHz
        var low = projection.frequencyAt(0.0)
        for (x in 0 until width) {
            val high = projection.frequencyAt((x + 1.0) / width)
            val a = maxOf(low, capture.lowHz)
            val b = minOf(high, capture.highHz)
            if (a < b) {
                // Shifted native FFT centers lie at low + i*rate/count. Intervals are half-open.
                val first = ceil((a - capture.lowHz) * scale).toInt().coerceIn(0, count)
                val end = ceil((b - capture.lowHz) * scale).toInt().coerceIn(0, count)
                if (first < end) {
                    starts[x] = first
                    ends[x] = end
                } else {
                    val coordinate = ((a + b) * .5 - capture.lowHz) * scale
                    starts[x] = floor(coordinate).toInt().coerceIn(0, count - 1)
                    ends[x] = starts[x] + 1
                    // This column contains no measured center. Interpolate only at expanded
                    // local scale, not in a compressed/partially clipped pixel. The final
                    // native bin retains its measured value up to the physical capture edge.
                    if ((high - low) * scale < 1.0 - 1e-9 && starts[x] < count - 1)
                        mix[x] = (coordinate - starts[x]).toFloat().coerceIn(0f, 1f)
                }
            }
            low = high
        }
    }

    fun peakAt(bins: PeakBins, x: Int): Float = bins.maximum(starts[x], ends[x])

    /**
     * Display level before palette mapping. Columns containing a native center keep that
     * measurement (or MAX for multiple centers), so narrow peaks and valleys are not diluted.
     * Between centers, horizontal linear interpolation never bridges an invalid measurement.
     */
    fun waterfallAt(bins: PeakBins, x: Int): Float {
        val first = starts[x]
        val end = ends[x]
        if (first == end) return Float.NaN
        if (end > first + 1) return bins.maximum(first, end)
        val a = bins.levelAt(first)
        val t = mix[x]
        if (t == 0f) return a
        val b = bins.levelAt(first + 1)
        if (!a.isFinite() || !b.isFinite()) return Float.NaN
        return (a.toDouble() + (b.toDouble() - a) * t).toFloat()
    }
}

/** Immutable dyadic peak tree. Full-resolution native bins are the leaves. */
class PeakBins(bins: FloatArray) {
    val count = bins.size
    private val leaf = Integer.highestOneBit(count - 1).let { if (count == 1) 1 else it shl 1 }
    private val tree = FloatArray(leaf * 2) { Float.NEGATIVE_INFINITY }

    init {
        require(count > 0)
        for (i in bins.indices) if (bins[i].isFinite()) tree[leaf + i] = bins[i]
        for (i in leaf - 1 downTo 1) tree[i] = maxOf(tree[i * 2], tree[i * 2 + 1])
    }

    fun levelAt(index: Int): Float = tree[leaf + index].let { if (it.isFinite()) it else Float.NaN }

    /** Query a half-open bin range without scanning its individual bins. */
    fun maximum(start: Int, end: Int): Float {
        var l = start + leaf
        var r = end + leaf
        var peak = Float.NEGATIVE_INFINITY
        while (l < r) {
            if (l and 1 != 0) peak = maxOf(peak, tree[l++])
            if (r and 1 != 0) peak = maxOf(peak, tree[--r])
            l /= 2
            r /= 2
        }
        return if (peak.isFinite()) peak else Float.NaN
    }
}
