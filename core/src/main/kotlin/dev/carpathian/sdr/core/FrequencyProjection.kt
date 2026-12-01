package dev.carpathian.sdr.core

/** Absolute RF bounds, including both edges (not necessarily usable tuner bandwidth). */
data class RfInterval(val lowHz: Double, val highHz: Double) {
    init {
        require(lowHz.isFinite() && highHz.isFinite() && lowHz <= highHz)
    }

    val widthHz: Double
        get() = highHz - lowHz

    fun intersect(other: RfInterval): RfInterval? {
        val low = maxOf(lowHz, other.lowHz)
        val high = minOf(highHz, other.highHz)
        return if (low <= high) RfInterval(low, high) else null
    }
}

enum class PlotRegion {
    LEFT,
    FOCUS,
    RIGHT,
}

/** Screen endpoints are fractions of the plot width, not physical pixels. */
data class PlotSegment(
    val region: PlotRegion,
    val rf: RfInterval,
    val left: Double,
    val right: Double,
) {
    fun frequencyAt(x: Double): Double = rf.lowHz + (x - left) / (right - left) * rf.widthHz

    fun screenAt(hz: Double): Double = left + (hz - rf.lowHz) / rf.widthHz * (right - left)
}

/**
 * Immutable, monotonic pixel↔absolute Hz projection for a single graph frame. Coordinates are
 * normalized to [0, 1] unless a plot width in pixels is explicitly supplied. Points outside the
 * visible RF domain return null; interval consumers must explicitly clip with [visible]. Capture
 * edges are not tuning eligibility checks. The linear factory preserves legacy zoom and centering,
 * including a viewport extending beyond the capture.
 */
class FrequencyProjection
private constructor(
    val capture: RfInterval,
    val focus: RfInterval,
    val zoom: Double,
    val segments: List<PlotSegment>,
) {
    val visible = RfInterval(segments.first().rf.lowHz, segments.last().rf.highHz)
    val hasFlanks: Boolean = segments.any { it.region != PlotRegion.FOCUS }

    /** Endpoints of actual focus/context boundaries, not a change of slope within the focus. */
    val flankSeams: List<PlotSegment> =
        segments.zipWithNext().mapNotNull { (a, b) -> a.takeIf { a.region != b.region } }

    fun regionAt(x: Double): PlotRegion {
        val point = x.coerceIn(0.0, 1.0)
        // Both seams belong to the focus for pointer-down arbitration.
        return segments
            .firstOrNull { it.region == PlotRegion.FOCUS && point in it.left..it.right }
            ?.region ?: segments.first { point in it.left..it.right }.region
    }

    fun frequencyAt(x: Double): Double {
        val point = x.coerceIn(0.0, 1.0)
        return segments.first { point <= it.right }.frequencyAt(point)
    }

    fun screenAt(hz: Double): Double? {
        if (hz !in visible.lowHz..visible.highHz) return null
        return segments.first { hz <= it.rf.highHz }.screenAt(hz)
    }

    fun frequencyAtPixel(pixel: Double, width: Double): Double {
        require(width.isFinite() && width > 0.0)
        return frequencyAt(pixel / width)
    }

    fun pixelAt(hz: Double, width: Double): Double? {
        require(width.isFinite() && width > 0.0)
        return screenAt(hz)?.times(width)
    }

    /** RF contained by a pixel column, in absolute Hz. */
    fun pixelInterval(column: Int, width: Int): RfInterval {
        require(column in 0 until width)
        return RfInterval(
            frequencyAt(column.toDouble() / width),
            frequencyAt((column + 1.0) / width),
        )
    }

    companion object {
        const val FOCUS_SHARE = 0.70

        fun capture(centerHz: Long, rate: Int): RfInterval {
            require(rate > 0)
            return RfInterval(centerHz - rate / 2.0, centerHz + rate / 2.0)
        }

        fun linear(centerHz: Long, rate: Int, viewport: FrequencyViewport): FrequencyProjection {
            val capture = capture(centerHz, rate)
            val focus =
                RfInterval(
                    capture.lowHz + viewport.left * rate.toDouble(),
                    capture.lowHz + viewport.right * rate.toDouble(),
                )
            return FrequencyProjection(
                capture,
                focus,
                viewport.zoom.toDouble(),
                listOf(PlotSegment(PlotRegion.FOCUS, focus, 0.0, 1.0)),
            )
        }

        fun focusContext(
            centerHz: Long,
            rate: Int,
            focusHz: Double,
            zoom: Double,
        ): FrequencyProjection {
            require(focusHz.isFinite() && zoom in 1.0..16.0)
            val capture = capture(centerHz, rate)
            if (zoom == 1.0)
                return FrequencyProjection(
                    capture,
                    capture,
                    zoom,
                    listOf(PlotSegment(PlotRegion.FOCUS, capture, 0.0, 1.0)),
                )
            val width = FOCUS_SHARE * rate / zoom
            val low = (focusHz - width / 2).coerceIn(capture.lowHz, capture.highHz - width)
            val high = minOf(capture.highHz, low + width)
            val focus = RfInterval(low, high)
            val leftHz = low - capture.lowHz
            val rightHz = capture.highHz - high
            val left = (1 - FOCUS_SHARE) * leftHz / (leftHz + rightHz)
            val right = if (rightHz == 0.0) 1.0 else left + FOCUS_SHARE
            val segments = buildList {
                if (leftHz > 0)
                    add(PlotSegment(PlotRegion.LEFT, RfInterval(capture.lowHz, low), 0.0, left))
                add(PlotSegment(PlotRegion.FOCUS, focus, left, right))
                if (rightHz > 0)
                    add(PlotSegment(PlotRegion.RIGHT, RfInterval(high, capture.highHz), right, 1.0))
            }
            return FrequencyProjection(capture, focus, zoom, segments)
        }

        /**
         * Receiver focus follows the actual listening frequency, always at x = 0.5, with a single
         * uniform RF scale of rate / zoom per normalized screen width. The middle 70% therefore
         * spans 0.70 * rate / zoom Hz, symmetric about the listener irrespective of its offset
         * within the capture. Only the outer flanks change their compression. If a capture edge
         * falls inside the nominal viewport, uncaptured pixels remain blank instead of changing the
         * focus scale. The Signal ID picker instead uses its independent [linear] viewport.
         */
        fun listeningCentered(
            centerHz: Long,
            rate: Int,
            listeningHz: Long,
            zoom: Double,
        ): FrequencyProjection {
            require(zoom in 1.0..16.0)
            val capture = capture(centerHz, rate)
            val tuned = listeningHz.toDouble()
            val halfSpan = rate / (2.0 * zoom)
            val halfFocus = halfSpan * FOCUS_SHARE
            val focus = RfInterval(tuned - halfFocus, tuned + halfFocus)
            // Include the complete capture, but never make a flank more magnified than the
            // focus or squeeze the focus against a capture edge. The bin mapper clips to the
            // actual capture (or historical row), leaving any extra RF interval blank.
            val low = minOf(capture.lowHz, tuned - halfSpan)
            val high = maxOf(capture.highHz, tuned + halfSpan)
            val flank = (1.0 - FOCUS_SHARE) / 2
            // At 1x keep normal tap/inspect semantics and no flank decoration. The same
            // geometry approaches 1x continuously; when tuned to RF center it is all linear.
            val leftRegion = if (zoom == 1.0) PlotRegion.FOCUS else PlotRegion.LEFT
            val rightRegion = if (zoom == 1.0) PlotRegion.FOCUS else PlotRegion.RIGHT
            return FrequencyProjection(
                capture,
                if (zoom == 1.0) RfInterval(low, high) else focus,
                zoom,
                listOf(
                    PlotSegment(leftRegion, RfInterval(low, focus.lowHz), 0.0, flank),
                    PlotSegment(PlotRegion.FOCUS, focus, flank, 1.0 - flank),
                    PlotSegment(rightRegion, RfInterval(focus.highHz, high), 1.0 - flank, 1.0),
                ),
            )
        }
    }
}

/** Native FFT is shifted: bin 0 is at the low capture edge; bin n/2 is at DC. */
fun fftBinCenterHz(capture: RfInterval, index: Int, count: Int): Double {
    require(index in 0 until count)
    return capture.lowHz + index * capture.widthHz / count
}
