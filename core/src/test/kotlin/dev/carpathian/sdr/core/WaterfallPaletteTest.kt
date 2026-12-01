package dev.carpathian.sdr.core

import kotlin.test.*
import org.junit.Test

class WaterfallPaletteTest {
    @Test
    fun originalPreviewMatchesLegacyNonuniformStops() {
        for (i in 0..255) {
            val fraction = i / 255f
            assertEquals(
                WaterfallHistory.color(-100f + fraction * 45f, -100f),
                WaterfallPalette.ORIGINAL.argb(fraction),
            )
        }
    }

    @Test
    fun recoloringPreservesRawLevelsClockAndMissingRows() {
        val history = WaterfallHistory(2, 3, 100)
        history.append(floatArrayOf(-80f, -30f), 0)
        history.append(floatArrayOf(-70f, -20f), 200)
        val before = history.version
        val level = history.levelAt(0f, 0f)
        val blue = IntArray(6)
        val amber = IntArray(6)
        history.pixels(-100f, blue, 90f, WaterfallPalette.COOL_BLUE)
        history.pixels(-100f, amber, 90f, WaterfallPalette.AMBER)
        assertNotEquals(blue[0], amber[0])
        assertEquals(before, history.version)
        assertEquals(level, history.levelAt(0f, 0f))
        assertTrue(history.levelAt(0f, .5f).isNaN())
        assertEquals(0xff000000.toInt(), blue[2])
        assertEquals(0xff000000.toInt(), amber[2])
    }

    @Test
    fun defaultMappingRemainsExactAndGapColorIsExplicit() {
        val history = WaterfallHistory(2, 2, 100)
        history.append(floatArrayOf(-80f, -20f), 0)
        val pixels = IntArray(4)
        history.pixels(-100f, pixels)
        assertEquals(WaterfallHistory.color(-80f, -100f), pixels[0])
        assertEquals(WaterfallHistory.color(-20f, -100f), pixels[1])
        assertEquals(WaterfallHistory.color(Float.NaN, -100f), pixels[2])
        history.pixels(
            -100f,
            pixels,
            palette = WaterfallPalette.ORIGINAL,
            emptyColor = 0xff000000.toInt(),
        )
        assertEquals(0xff000000.toInt(), pixels[2])
    }

    @Test
    fun palettesClampExtremeInputsAndRemainOpaque() {
        WaterfallPalette.entries.forEach { palette ->
            assertEquals(palette.argb(0f), palette.argb(Float.NEGATIVE_INFINITY))
            assertEquals(palette.argb(1f), palette.argb(Float.POSITIVE_INFINITY))
            assertEquals(palette.argb(0f), palette.argb(Float.NaN))
            for (i in 0..255) assertEquals(255, palette.argb(i / 255f) ushr 24)
        }
        assertEquals(0xff000000.toInt(), WaterfallPalette.GRAYSCALE.argb(0f))
        assertEquals(0xffffffff.toInt(), WaterfallPalette.GRAYSCALE.argb(1f))
    }

    @Test
    fun grayscaleProgressesFromDarkToBrightWithoutHue() {
        var previous = -1
        for (i in 0..255) {
            val c = WaterfallPalette.GRAYSCALE.argb(i / 255f)
            val red = (c ushr 16) and 255
            assertEquals(red, (c ushr 8) and 255)
            assertEquals(red, c and 255)
            assertTrue(red >= previous)
            previous = red
        }
    }
}
