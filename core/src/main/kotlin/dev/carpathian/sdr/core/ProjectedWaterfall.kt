package dev.carpathian.sdr.core

/**
 * Bounded, reusable plot-resolution cache. New rows alone are recolored at constant geometry and
 * levels. When the projection changes, range queries use cached row peaks, not raw scans.
 */
class ProjectedWaterfall(private val rows: Int, val width: Int) {
    private var oldPixels = IntArray(rows * width)
    private var workPixels = IntArray(rows * width)

    private var oldRows = arrayOfNulls<WaterfallRow>(rows)
    private var newRows = arrayOfNulls<WaterfallRow>(rows)
    private var version = -1L
    private var owner: WaterfallHistory? = null
    private var projection: FrequencyProjection? = null
    private var floor = Float.NaN
    private var range = Float.NaN
    private var palette = WaterfallPalette.ORIGINAL
    private var gapColor = 0
    private val ranges = HashMap<Pair<WaterfallSpan, Int>, ProjectedBinRanges>()
    private val oldIndices = java.util.IdentityHashMap<WaterfallRow, Int>(rows)

    fun render(
        history: WaterfallHistory,
        view: FrequencyProjection,
        floorDb: Float,
        rangeDb: Float,
        color: WaterfallPalette,
        empty: Int,
    ): Boolean {
        val geometryChanged = projection !== view || owner !== history
        val recolor =
            geometryChanged ||
                floor != floorDb ||
                range != rangeDb ||
                palette != color ||
                gapColor != empty
        if (!recolor && version == history.version) return false
        val next = history.snapshot(newRows)
        if (geometryChanged) ranges.clear()
        oldIndices.clear()
        if (!recolor) oldRows.forEachIndexed { i, row -> if (row != null) oldIndices[row] = i }
        for (y in 0 until rows) {
            val row = newRows[y]
            val offset = y * width
            if (row == null) {
                workPixels.fill(empty, offset, offset + width)
            } else {
                val previous = oldIndices[row]
                if (previous != null) {
                    oldPixels.copyInto(workPixels, offset, previous * width, (previous + 1) * width)
                } else {
                    val mapping =
                        ranges.getOrPut(row.span to row.bins.count) {
                            ProjectedBinRanges(view, row.span.capture, row.bins.count, width)
                        }
                    for (x in 0 until width) {
                        val db = mapping.waterfallAt(row.bins, x)
                        workPixels[offset + x] =
                            when {
                                !db.isFinite() -> empty
                                color == WaterfallPalette.ORIGINAL ->
                                    WaterfallHistory.color(db, floorDb, rangeDb)
                                else -> color.argb((db - floorDb) / rangeDb)
                            }
                    }
                }
            }
        }
        // Remove mappings for evicted rows; bounded even with frequent retunes.
        if (ranges.size > rows)
            ranges.keys.retainAll(
                newRows.mapNotNull { it?.let { row -> row.span to row.bins.count } }.toSet()
            )
        val swapPixels = oldPixels
        oldPixels = workPixels
        workPixels = swapPixels
        val swapRows = oldRows
        oldRows = newRows
        newRows = swapRows
        newRows.fill(null)
        oldIndices.clear()
        owner = history
        projection = view
        floor = floorDb
        range = rangeDb
        palette = color
        gapColor = empty
        version = next
        return true
    }

    /** Latest completed pixels, newest row first. The array remains renderer-owned. */
    fun renderedPixels(): IntArray = oldPixels

    /** The immutable row in the last drawn image, not the potentially advanced live ring. */
    fun renderedRowAt(history: WaterfallHistory, view: FrequencyProjection, y: Float): WaterfallRow? =
        if (owner === history && projection === view && y in 0f..<1f)
            oldRows[(y * rows).toInt().coerceAtMost(rows - 1)]
        else null
}
