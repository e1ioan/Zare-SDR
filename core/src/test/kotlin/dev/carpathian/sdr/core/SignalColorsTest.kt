package dev.carpathian.sdr.core

import kotlin.test.*

class SignalColorsTest {
    @Test
    fun allPalettesClampAndExposeTheSameWaterfallMapping() {
        for (palette in WaterfallPalette.entries) {
            val colors = SignalColors(0xffeeeeee.toInt(), palette)
            for (level in listOf(Float.NaN, -1f, 0f, .25f, .5f, 1f, 2f)) assertEquals(
                palette.argb(level),
                colors.levelArgb(level),
            )
        }
    }

    @Test
    fun markerHasDistinctHueFromEverySelectableTraceIncludingMonochrome() {
        for (trace in listOf(0xffeeeeee, 0xffe7b35b, 0xff4dd3e4, 0xff68dc88, 0xffff8b38)) {
            val colors = SignalColors(trace.toInt(), WaterfallPalette.GRAYSCALE)
            val marker = colors.markerArgb
            assertNotEquals(trace.toInt(), marker)
            val difference =
                listOf(16, 8, 0).sumOf {
                    val d = ((marker ushr it) and 255) - ((trace.toInt() ushr it) and 255)
                    d * d
                }
            assertTrue(difference > 60000, "Insufficient marker/trace separation")
        }
    }
}
