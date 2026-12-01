package dev.carpathian.sdr

/** Fixed vertical scales relative to the default split, independent of slider position. */
internal object ReceiverPlotScale {
    const val DEFAULT_SPECTRUM = .34f
    const val DEFAULT_WATERFALL = .66f
    const val DEFAULT_VISIBLE_ROWS = 160
    // 75% exposes ~182 rows at the default row pitch. Keep a bounded margin above that.
    const val HISTORY_ROWS = 192

    fun spectrumRange(referenceDb: Float, fraction: Float) =
        referenceDb * fraction / DEFAULT_SPECTRUM

    fun visibleRows(fraction: Float) = DEFAULT_VISIBLE_ROWS * fraction / DEFAULT_WATERFALL

    fun bitmapHeight(viewHeight: Float, fraction: Float, rows: Int) =
        viewHeight * rows / visibleRows(fraction)

    fun historyY(viewY: Float, fraction: Float, rows: Int) =
        viewY.coerceIn(0f, 1f) * visibleRows(fraction) / rows
}
