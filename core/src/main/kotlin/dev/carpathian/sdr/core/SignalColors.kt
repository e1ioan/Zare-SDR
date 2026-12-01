package dev.carpathian.sdr.core

/** Shared presentation colors; neither signal levels nor decoder/DSP configuration. */
data class SignalColors(val spectrumArgb: Int, val waterfall: WaterfallPalette) {
    fun levelArgb(fraction: Float): Int = waterfall.argb(fraction)

    /** A contrasting hue for a current-position marker, independent of monochrome chrome. */
    val markerArgb: Int
        get() {
            val candidates = intArrayOf(0xffff6d00.toInt(), 0xff00bfff.toInt(), 0xffff00cc.toInt())
            fun distance(c: Int): Int =
                listOf(16, 8, 0).sumOf { shift ->
                    val d = ((c ushr shift) and 255) - ((spectrumArgb ushr shift) and 255)
                    d * d
                }
            return candidates.maxBy { distance(it) }
        }
}
