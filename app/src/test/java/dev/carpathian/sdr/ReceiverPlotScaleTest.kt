package dev.carpathian.sdr

import dev.carpathian.sdr.core.WaterfallHistory
import org.junit.Assert.*
import org.junit.Test

class ReceiverPlotScaleTest {
    @Test
    fun spectrumRetainsDbPerPixelWhileShowingMoreRange() {
        val fullHeight = 1000f
        val referenceRange = 45f
        val signalAboveFloor = 18f
        val expectedPixels = fullHeight * .34f * signalAboveFloor / referenceRange
        for (fraction in listOf(.25f, .34f, .5f, .75f)) {
            val range = ReceiverPlotScale.spectrumRange(referenceRange, fraction)
            val pixelsAboveFloor = fullHeight * fraction * signalAboveFloor / range
            assertEquals(expectedPixels, pixelsAboveFloor, .001f)
        }
        assertTrue(ReceiverPlotScale.spectrumRange(referenceRange, .75f) > referenceRange)
        assertTrue(ReceiverPlotScale.spectrumRange(referenceRange, .25f) < referenceRange)
    }

    @Test
    fun waterfallRetainsRowPitchAndHasEnoughHistoryAtBothLimits() {
        val fullHeight = 1000f
        val rows = ReceiverPlotScale.HISTORY_ROWS
        val expectedPitch = fullHeight * .66f / 160
        for (fraction in listOf(.25f, .5f, .66f, .75f)) {
            val bitmapHeight = ReceiverPlotScale.bitmapHeight(fullHeight * fraction, fraction, rows)
            assertEquals(expectedPitch, bitmapHeight / rows, .001f)
            assertTrue(ReceiverPlotScale.visibleRows(fraction) <= rows)
        }
        assertEquals(160f, ReceiverPlotScale.visibleRows(.66f), .001f)
        assertTrue(ReceiverPlotScale.visibleRows(.75f) > 160)
    }

    @Test
    fun inspectionSelectsTheDisplayedOriginalRowAfterResizeWithoutChangingHistory() {
        val history = WaterfallHistory(width = 1, rows = ReceiverPlotScale.HISTORY_ROWS)
        repeat(history.rows) { row ->
            history.append(floatArrayOf(row.toFloat()), row * history.rowNanos)
        }
        val version = history.version
        for (fraction in listOf(.25f, .66f, .75f)) {
            val bitmapHeight =
                ReceiverPlotScale.bitmapHeight(1000f * fraction, fraction, history.rows)
            val pixelY = bitmapHeight * (20.5f / history.rows)
            val viewY = pixelY / (1000f * fraction)
            val originalY = ReceiverPlotScale.historyY(viewY, fraction, history.rows)
            assertEquals(history.rows - 21f, history.levelAt(.5f, originalY), 0f)
        }
        assertEquals(version, history.version)
    }
}
