package dev.carpathian.sdr.core

import kotlin.math.max

/** The RF coordinates of one captured spectrum row. */
data class WaterfallSpan(val centerHz: Long = 0, val rate: Int = 1_024_000) {
    init {
        require(rate > 0)
    }

    fun fractionAt(frequencyHz: Double): Double = 0.5 + (frequencyHz - centerHz) / rate

    val capture: RfInterval
        get() = FrequencyProjection.capture(centerHz, rate)

    fun leftIn(view: FrequencyViewport, current: WaterfallSpan): Double =
        (current.fractionAt(centerHz - rate / 2.0) - view.left) * view.zoom

    fun widthIn(view: FrequencyViewport, current: WaterfallSpan): Double =
        rate.toDouble() / current.rate * view.zoom
}

/** Immutable captured row. A renderer may keep references across ring advances. */
class WaterfallRow(val span: WaterfallSpan, val bins: PeakBins) {
    fun levelAt(frequencyHz: Double): Float {
        val fraction = span.fractionAt(frequencyHz)
        if (fraction !in 0.0..<1.0) return Float.NaN
        return bins.levelAt((fraction * bins.count).toInt().coerceIn(0, bins.count - 1))
    }
}

/**
 * Bounded spectrum history in sample time. Missing intervals stay blank rather than stretching the
 * previous spectrum across gaps. Newest interval is at top.
 */
class WaterfallHistory(
    val width: Int = 2048,
    val rows: Int = 160,
    val rowNanos: Long = 100_000_000,
) {
    init {
        require(width > 0 && rows > 0 && rowNanos > 0)
    }

    private val history = arrayOfNulls<WaterfallRow>(rows)
    private var head = 0
    private var bucket = -1L
    @Volatile
    var version = 0L
        private set

    @Synchronized
    fun levelAt(x: Float, y: Float): Float {
        val column = (x * width).toInt().coerceIn(0, width - 1)
        val row = (y * rows).toInt().coerceIn(0, rows - 1)
        return history[(head + row) % rows]?.bins?.levelAt(column) ?: Float.NaN
    }

    /** Inspect a fixed RF frequency even when this row was captured before a retune. */
    @Synchronized
    fun levelAt(frequencyHz: Double, y: Float): Float {
        return rowAt(y)?.levelAt(frequencyHz) ?: Float.NaN
    }

    /** Snapshot just one historical row for a delayed, confirmed inspection tap. */
    @Synchronized
    fun rowAt(y: Float): WaterfallRow? =
        history[(head + (y * rows).toInt().coerceIn(0, rows - 1)) % rows]

    @Synchronized
    fun reset() {
        history.fill(null)
        head = 0
        bucket = -1
        version++
    }

    @Synchronized
    fun separator() {
        head = (head + rows - 1) % rows
        history[head] = null
        version++
    }

    @Synchronized
    fun append(bins: FloatArray, elapsedNanos: Long, span: WaterfallSpan = WaterfallSpan()) {
        require(bins.isNotEmpty() && elapsedNanos >= 0)
        val next = elapsedNanos / rowNanos
        if (next <= bucket) return
        val advance = if (bucket < 0) 1 else (next - bucket).coerceAtMost(rows.toLong()).toInt()
        repeat(advance) {
            head = (head + rows - 1) % rows
            history[head] = null
        }
        val retained =
            if (width == bins.size) bins
            else
                FloatArray(width) { x ->
                    val begin = x * bins.size / width
                    val end = max(begin + 1, (x + 1) * bins.size / width).coerceAtMost(bins.size)
                    var peak = Float.NEGATIVE_INFINITY
                    for (i in begin until end) if (bins[i].isFinite()) peak = max(peak, bins[i])
                    peak
                }
        history[head] = WaterfallRow(span, PeakBins(retained))
        bucket = next
        version++
    }

    /** Copy only immutable row references under the worker lock. Render outside it. */
    @Synchronized
    fun snapshot(output: Array<WaterfallRow?>): Long {
        require(output.size == rows)
        for (y in 0 until rows) output[y] = history[(head + y) % rows]
        return version
    }

    /** Caller owns a reusable ARGB array. Snapshot and palette mapping are atomic. */
    fun pixels(floorDb: Float, output: IntArray, rangeDb: Float = 45f): Long =
        pixels(floorDb, output, rangeDb, WaterfallPalette.ORIGINAL)

    fun pixels(
        floorDb: Float,
        output: IntArray,
        rangeDb: Float = 45f,
        palette: WaterfallPalette,
        emptyColor: Int = palette.emptyColor,
        rowSpans: Array<WaterfallSpan?>? = null,
    ): Long {
        require(
            floorDb.isFinite() &&
                floorDb < 0 &&
                output.size == width * rows &&
                rangeDb.isFinite() &&
                rangeDb > 0
        )
        require(rowSpans == null || rowSpans.size == rows)
        val captured = arrayOfNulls<WaterfallRow>(rows)
        val capturedVersion = snapshot(captured)
        for (y in 0 until rows) {
            val row = captured[y]
            rowSpans?.set(y, row?.span)
            for (x in 0 until width) {
                val db = row?.bins?.levelAt(x) ?: Float.NaN
                output[y * width + x] =
                    when {
                        !db.isFinite() -> emptyColor
                        palette == WaterfallPalette.ORIGINAL -> color(db, floorDb, rangeDb)
                        else -> palette.argb((db - floorDb) / rangeDb)
                    }
            }
        }
        return capturedVersion
    }

    companion object {
        private val palette =
            intArrayOf(
                0xff020406.toInt(),
                0xff06101a.toInt(),
                0xff00cfe5.toInt(),
                0xffffdf62.toInt(),
                0xfff44838.toInt(),
            )
        private val stops = floatArrayOf(0f, .15f, .35f, .70f, 1f)

        fun color(db: Float, floorDb: Float, rangeDb: Float = 45f): Int {
            if (!db.isFinite()) return 0xff20242b.toInt()
            val value = ((db - floorDb) / rangeDb).coerceIn(0f, 1f)
            var a = 0
            while (a < stops.lastIndex - 1 && value >= stops[a + 1]) a++
            val b = (a + 1).coerceAtMost(palette.lastIndex)
            val f = ((value - stops[a]) / (stops[b] - stops[a])).coerceIn(0f, 1f)
            var result = 0xff000000.toInt()
            for (shift in 16 downTo 0 step 8) {
                val low = (palette[a] ushr shift) and 255
                val high = (palette[b] ushr shift) and 255
                result = result or ((low + (high - low) * f).toInt() shl shift)
            }
            return result
        }
    }
}
