package dev.carpathian.sdr.core.textpaint

/**
 * How a bitmap maps onto the spectrogram: each column lasts [columnMs], each row is a tone [rowHz]
 * apart, centred on [centerHz] (0 for complex baseband, about 1500 Hz for FM voice audio). [rows]
 * is the bitmap height the rasteriser should produce for this preset, and [maxColumns] the longest
 * piece that still fits one dense view (160 spectrogram windows).
 */
data class PaintSpec(
    val columnMs: Double,
    val rowHz: Double,
    val centerHz: Double,
    val edgeRampMs: Double,
    val rows: Int,
    val maxColumns: Int,
) {
    init {
        require(columnMs in 0.5..2000.0 && rowHz in 5.0..20_000.0)
        require(edgeRampMs in 0.0..50.0 && centerHz.isFinite())
        require(rows in 1..TextBitmap.MAX_ROWS && maxColumns in 8..TextBitmap.MAX_COLUMNS)
    }

    /** Total painted bandwidth (top row to bottom row plus one row of tone width). */
    val spanHz: Double
        get() = rows * rowHz

    /** Row 0 (top of the bitmap) gets the highest frequency. */
    fun rowHz(row: Int, rows: Int) = centerHz + ((rows - 1) / 2.0 - row) * rowHz

    fun durationMs(columns: Int) = columns * columnMs

    companion object {
        /**
         * RF, for the Signal ID burst spectrogram (128-pt FFT at 64 kS/s: 2 ms window, 1 ms step,
         * 500 Hz bins). Block: 20 rows x 800 Hz = 16 kHz tall. Script: 22 rows x 700 Hz = 15.4 kHz,
         * so the target width must be at least 18 kHz. 160 windows of 1 ms limit a piece to ~155
         * ms.
         */
        val RF_BLOCK = PaintSpec(2.0, 800.0, 0.0, .5, rows = 20, maxColumns = 76)
        val RF_SCRIPT = PaintSpec(1.6, 700.0, 0.0, .5, rows = 22, maxColumns = 96)

        /**
         * FM voice audio (stays inside 300-3000 Hz), for an audio spectrogram with a 15-20 ms FFT.
         * Block: 18 rows from 331.25 to 2668.75 Hz. Script: 20 x 115 Hz = about 410-2590 Hz.
         */
        val AUDIO_BLOCK = PaintSpec(16.0, 137.5, 1500.0, 5.0, rows = 18, maxColumns = 120)
        val AUDIO_SCRIPT = PaintSpec(10.0, 115.0, 1500.0, 5.0, rows = 20, maxColumns = 125)
    }
}
