package dev.carpathian.sdr.core

import kotlin.test.*
import org.junit.Test

class WaterfallHistoryTest {
    @Test
    fun historyUsesRecordedRfCoordinatesAcrossTuningAndZoom() {
        val center = 100_000_000L
        val original = WaterfallSpan(center, 1_024_000)
        val shifted = WaterfallSpan(center + 256_000, original.rate)
        val h = WaterfallHistory(4, 4, 100)
        h.append(floatArrayOf(-80f, -80f, -20f, -80f), 0, original)
        val zoomed = FrequencyViewport(2f, .75f)
        val recentered = FrequencyViewport(2f)
        assertEquals(-1.0, original.leftIn(zoomed, original), 0.0)
        assertEquals(-1.0, original.leftIn(recentered, shifted), 0.0)
        assertEquals(2.0, original.widthIn(zoomed, original), 0.0)
        assertEquals(0.0, original.leftIn(FrequencyViewport(), original), 0.0)
        assertEquals(0.0, original.leftIn(FrequencyViewport(2f, .25f), original), 0.0)

        h.separator()
        h.append(floatArrayOf(-80f, -20f, -80f, -80f), 100, shifted)
        val spans = arrayOfNulls<WaterfallSpan>(h.rows)
        h.pixels(
            -100f,
            IntArray(h.rows * h.width),
            palette = WaterfallPalette.ORIGINAL,
            rowSpans = spans,
        )
        assertContentEquals(arrayOf(shifted, null, original, null), spans)
        assertEquals(-20f, h.levelAt(center.toDouble(), 0f))
        assertEquals(-20f, h.levelAt(center.toDouble(), .5f))
        assertTrue(h.levelAt(center.toDouble(), .25f).isNaN())
        assertTrue(h.levelAt(center + 600_000.0, .5f).isNaN())
        assertTrue(h.levelAt(center - 400_000.0, 0f).isNaN())
        h.reset()
        h.pixels(
            -100f,
            IntArray(h.rows * h.width),
            palette = WaterfallPalette.ORIGINAL,
            rowSpans = spans,
        )
        assertTrue(spans.all { it == null })
    }

    @Test
    fun rowsAreNewestFirstAndEachPixelRetainsNarrowPeaks() {
        val h = WaterfallHistory(2, 3, 100)
        h.append(floatArrayOf(-100f, -20f, -80f, -90f), 0)
        h.append(floatArrayOf(-40f, -50f, -60f, -70f), 100)
        val pixels = IntArray(6)
        h.pixels(-100f, pixels)
        assertEquals(WaterfallHistory.color(-40f, -100f), pixels[0])
        assertEquals(WaterfallHistory.color(-60f, -100f), pixels[1])
        assertEquals(WaterfallHistory.color(-20f, -100f), pixels[2])
        assertEquals(WaterfallHistory.color(-80f, -100f), pixels[3])
        assertEquals(WaterfallHistory.color(Float.NaN, -100f), pixels[4])
    }

    @Test
    fun missingTimeIsBlankRepeatedIntervalsAreSkippedAndResetClears() {
        val h = WaterfallHistory(1, 3, 100)
        val p = IntArray(3)
        h.append(floatArrayOf(-10f), 0)
        val oldVersion = h.version
        h.append(floatArrayOf(-90f), 50)
        assertEquals(oldVersion, h.version)
        h.append(floatArrayOf(-40f), 200)
        h.pixels(-100f, p)
        assertEquals(WaterfallHistory.color(-40f, -100f), p[0])
        assertEquals(WaterfallHistory.color(Float.NaN, -100f), p[1])
        assertEquals(WaterfallHistory.color(-10f, -100f), p[2])
        h.append(floatArrayOf(-60f), 1000)
        h.pixels(-100f, p)
        assertEquals(WaterfallHistory.color(Float.NaN, -100f), p[2])
        val previous = p[0]
        h.pixels(-80f, p)
        assertNotEquals(previous, p[0])
        h.reset()
        h.pixels(-80f, p)
        assertTrue(p.all { it == WaterfallHistory.color(Float.NaN, -80f) })
    }

    @Test
    fun paletteBoundsAndInvalidLevelsStayFiniteAndOpaque() {
        assertEquals(WaterfallHistory.color(-100f, -100f), WaterfallHistory.color(-200f, -100f))
        assertEquals(WaterfallHistory.color(0f, -100f), WaterfallHistory.color(20f, -100f))
        assertEquals(255, WaterfallHistory.color(Float.NaN, -100f) ushr 24)
    }
}
