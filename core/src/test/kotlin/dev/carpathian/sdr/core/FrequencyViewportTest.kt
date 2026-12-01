package dev.carpathian.sdr.core

import kotlin.test.*
import org.junit.Test

class FrequencyViewportTest {
    @Test
    fun centerHairAndGraphTapMappingFollowTheChannel() {
        val v = FrequencyViewport(4f, 0.6f)
        assertEquals(0.5f, v.screen(0.6f), 0.00001f)
        for (x in listOf(0f, 0.3f, 1f)) assertEquals(x, v.screen(v.frequency(x)), 0.00001f)
        assertEquals(0.25f, v.right - v.left, 0.00001f)
    }

    @Test
    fun zoomCannotExceedCapturedBandwidth() {
        assertEquals(1f, FrequencyViewport().right - FrequencyViewport().left)
        assertFailsWith<IllegalArgumentException> { FrequencyViewport(0.5f) }
        assertFailsWith<IllegalArgumentException> { FrequencyViewport(17f) }
    }

    @Test
    fun retuneSeparatorKeepsOldWaterfallPixels() {
        val h = WaterfallHistory(1, 3)
        h.append(floatArrayOf(-30f), 0)
        val before = IntArray(3)
        h.pixels(-100f, before)
        h.separator()
        val after = IntArray(3)
        h.pixels(-100f, after)
        assertEquals(before[0], after[1])
        assertEquals(WaterfallHistory.color(Float.NaN, -100f), after[0])
    }
}
