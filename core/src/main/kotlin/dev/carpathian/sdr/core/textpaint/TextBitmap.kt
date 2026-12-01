package dev.carpathian.sdr.core.textpaint

/**
 * Grayscale picture to paint into a spectrogram. Row 0 is the top row, which becomes the highest
 * frequency. Values are 0 (dark) to 1 (full brightness), row-major.
 */
class TextBitmap(val rows: Int, val columns: Int, private val pixels: FloatArray) {
    init {
        require(rows in 1..MAX_ROWS) { "rows must be 1..$MAX_ROWS" }
        require(columns in 1..MAX_COLUMNS) { "columns must be 1..$MAX_COLUMNS" }
        require(pixels.size == rows * columns)
        require(pixels.all { it.isFinite() && it in 0f..1f }) { "pixels must be 0..1" }
    }

    operator fun get(row: Int, column: Int): Float = pixels[row * columns + column]

    fun rowIsBlank(row: Int) = (0 until columns).all { this[row, it] < BLANK }

    fun columnIsBlank(column: Int) = (0 until rows).all { this[it, column] < BLANK }

    /** Columns [from, until) as a new bitmap. */
    fun slice(from: Int, until: Int): TextBitmap {
        require(from in 0 until until && until <= columns)
        val width = until - from
        return TextBitmap(
            rows,
            width,
            FloatArray(rows * width) { this[it / width, from + it % width] },
        )
    }

    /**
     * Split a long line into pieces of at most [maxColumns], cutting only at blank columns (the
     * gaps between letters or words) and dropping the blank columns at each cut. A piece that has
     * no blank column within the limit is cut hard at the limit.
     */
    fun split(maxColumns: Int): List<TextBitmap> {
        require(maxColumns >= 8)
        val pieces = mutableListOf<TextBitmap>()
        var start = 0
        while (start < columns) {
            while (start < columns && columnIsBlank(start)) start++
            if (start >= columns) break
            var end = minOf(columns, start + maxColumns)
            if (end < columns) {
                // Prefer the widest blank run (a word gap) in the last half of the window.
                var cut = -1
                var bestRun = 0
                var run = 0
                for (c in start + maxColumns / 2 until end) {
                    run = if (columnIsBlank(c)) run + 1 else 0
                    if (run > 0 && run >= bestRun) {
                        bestRun = run
                        cut = c - run + 1
                    }
                }
                if (cut > start) end = cut
            }
            var last = end
            while (last > start && columnIsBlank(last - 1)) last--
            pieces += slice(start, last)
            start = end
        }
        return pieces
    }

    companion object {
        const val MAX_ROWS = 64
        const val MAX_COLUMNS = 16_384
        private const val BLANK = .05f

        /** Test helper: one string per row, '#' is a lit pixel. */
        fun fromRows(vararg lines: String): TextBitmap {
            require(lines.isNotEmpty() && lines.all { it.length == lines[0].length })
            val width = lines[0].length
            return TextBitmap(
                lines.size,
                width,
                FloatArray(lines.size * width) {
                    if (lines[it / width][it % width] == '#') 1f else 0f
                },
            )
        }
    }
}
