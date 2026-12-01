package dev.carpathian.sdr.core

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.round

/**
 * Display-only PCHIP on uniformly spaced native bin centers. Slopes use the harmonic mean in
 * the interior and the shape-limited one-sided derivative at finite-run endpoints. A missing
 * bin breaks the curve; it is never bridged by interpolation.
 */
internal object MonotoneBinCurve {
    private fun interior(a: Double, b: Double): Double =
        if (a * b > 0.0) 2 * a * b / (a + b) else 0.0

    private fun endpoint(d: Double, adjacent: Double): Double {
        val slope = (3 * d - adjacent) / 2
        return when {
            slope * d <= 0.0 -> 0.0
            d * adjacent < 0.0 && abs(slope) > 3 * abs(d) -> 3 * d
            else -> slope
        }
    }

    fun at(bins: PeakBins, index: Int, fraction: Float): Float {
        val a = bins.levelAt(index)
        if (fraction == 0f || index == bins.count - 1) return a
        val b = bins.levelAt(index + 1)
        if (fraction == 1f) return b
        if (!a.isFinite() || !b.isFinite()) return Float.NaN
        if (a == b) return a
        val d = b.toDouble() - a
        val before = if (index > 0) bins.levelAt(index - 1) else Float.NaN
        val after = if (index + 2 < bins.count) bins.levelAt(index + 2) else Float.NaN
        val m0 =
            when {
                before.isFinite() -> interior(a.toDouble() - before, d)
                after.isFinite() -> endpoint(d, after.toDouble() - b)
                else -> d
            }
        val m1 =
            when {
                after.isFinite() -> interior(d, after.toDouble() - b)
                before.isFinite() -> endpoint(d, a.toDouble() - before)
                else -> d
            }
        val t = fraction.toDouble()
        val value = a + t * (m0 + t * (3 * d - 2 * m0 - m1 + t * (m0 + m1 - 2 * d)))
        // Guard only against floating-point roundoff; the PCHIP slopes are shape-preserving.
        return value.coerceIn(minOf(a, b).toDouble(), maxOf(a, b).toDouble()).toFloat()
    }
}

/**
 * Cached spectrum path geometry (normalized screen X and native bin ranges/coordinates).
 * Compressed runs keep one MAX sample per column. Expanded segments use exact native bin
 * centers plus samples of the monotone cubic at <=1-pixel spacing; a path through these points
 * preserves measured extrema even when bin centers fall between screen pixels. At a mixed
 * seam, clip the MAX interval to the compressed side and sample the same RF at the expanded
 * boundary. No change to the projection or the measurements used by non-display consumers.
 */
class ProjectedSpectrum(
    projection: FrequencyProjection,
    capture: RfInterval,
    count: Int,
    width: Int,
) {
    private var xs = FloatArray(width * 2 + 32)
    private var starts = IntArray(xs.size)
    private var ends = IntArray(xs.size)
    private var fractions = FloatArray(xs.size)
    var size = 0
        private set

    init {
        require(count > 0 && width > 0 && capture.widthHz > 0)
        val scale = count / capture.widthHz
        val overlap = projection.visible.intersect(capture)
        if (overlap != null && overlap.widthHz > 0) {
            val clipLeft = projection.screenAt(overlap.lowHz)!!
            val clipRight = projection.screenAt(overlap.highHz)!!
            val segments = projection.segments

            fun expanded(s: PlotSegment) =
                s.rf.widthHz * scale / ((s.right - s.left) * width) < 1.0 - 1e-9

            fun aggregate(left: Double, right: Double) {
                val firstColumn = floor(left * width).toInt().coerceIn(0, width - 1)
                val endColumn = ceil(right * width).toInt().coerceIn(0, width)
                for (column in firstColumn until endColumn) {
                    val x0 = maxOf(left, column.toDouble() / width)
                    val x1 = minOf(right, (column + 1.0) / width)
                    val a = maxOf(projection.frequencyAt(x0), capture.lowHz)
                    val b = minOf(projection.frequencyAt(x1), capture.highHz)
                    if (a >= b) continue
                    var start = ceil((a - capture.lowHz) * scale).toInt().coerceIn(0, count)
                    var end = ceil((b - capture.lowHz) * scale).toInt().coerceIn(0, count)
                    if (start == end) {
                        // A partial column at a seam/edge can contain no bin center.
                        start =
                            floor(((a + b) * .5 - capture.lowHz) * scale)
                                .toInt()
                                .coerceIn(0, count - 1)
                        end = start + 1
                    }
                    append(((x0 + x1) * .5).toFloat(), start, end, 0f)
                }
            }

            fun coordinate(hz: Double): Double {
                val u = ((hz - capture.lowHz) * scale).coerceIn(0.0, count.toDouble())
                val nearest = round(u)
                // Absolute Hz arithmetic can round an exact native knot by a tiny fraction.
                return if (abs(u - nearest) < 1e-8) nearest else u
            }

            fun sample(x: Double, u: Double) {
                val index = floor(u).toInt().coerceIn(0, count - 1)
                val t = if (index == count - 1) 0f else (u - index).toFloat()
                append(x.toFloat(), index, index, t)
            }

            fun interpolate(segment: PlotSegment, left: Double, right: Double) {
                val begin = coordinate(segment.frequencyAt(left))
                val end = coordinate(segment.frequencyAt(right))
                sample(left, begin)
                for (i in floor(begin).toInt() until ceil(end).toInt()) {
                    val a = maxOf(begin, i.toDouble())
                    val b = minOf(end, i + 1.0)
                    if (a >= b) continue
                    val x0 = if (a == begin) left else segment.screenAt(capture.lowHz + a / scale)
                    val x1 = if (b == end) right else segment.screenAt(capture.lowHz + b / scale)
                    val steps = ceil((x1 - x0) * width).toInt().coerceAtLeast(1)
                    for (j in 1..steps) {
                        if (j == steps) sample(x1, b)
                        else {
                            val t = j.toDouble() / steps
                            sample(x0 + (x1 - x0) * t, a + (b - a) * t)
                        }
                    }
                }
            }

            var i = 0
            while (i < segments.size) {
                val segment = segments[i]
                val left = maxOf(clipLeft, segment.left)
                if (expanded(segment)) {
                    val right = minOf(clipRight, segment.right)
                    if (left < right) interpolate(segment, left, right)
                    i++
                } else {
                    // Adjacent compressed regions share the old, full-column MAX reduction.
                    var last = i
                    while (last + 1 < segments.size && !expanded(segments[last + 1])) last++
                    val right = minOf(clipRight, segments[last].right)
                    if (left < right) aggregate(left, right)
                    i = last + 1
                }
            }
        }
    }

    private fun append(x: Float, start: Int, end: Int, fraction: Float) {
        // Two expanded segments may meet at an identical boundary sample. Keep one knot.
        if (size > 0 && xs[size - 1] == x && starts[size - 1] == ends[size - 1] && start == end) {
            starts[size - 1] = start
            ends[size - 1] = end
            fractions[size - 1] = fraction
            return
        }
        if (size == xs.size) {
            xs = xs.copyOf(size * 2)
            starts = starts.copyOf(xs.size)
            ends = ends.copyOf(xs.size)
            fractions = fractions.copyOf(xs.size)
        }
        xs[size] = x
        starts[size] = start
        ends[size] = end
        fractions[size] = fraction
        size++
    }

    fun xAt(index: Int): Float = xs[index]

    fun levelAt(bins: PeakBins, index: Int): Float {
        val first = starts[index]
        val end = ends[index]
        return when {
            end == first -> MonotoneBinCurve.at(bins, first, fractions[index])
            end == first + 1 -> bins.levelAt(first)
            else -> bins.maximum(first, end)
        }
    }
}
