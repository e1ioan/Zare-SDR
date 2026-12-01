package dev.carpathian.sdr.core

import kotlin.test.*
import org.junit.Test

class ScreenHistoryTest {
    @Test
    fun backReturnsToPreviousVisitsIncludingRadioRecallWithoutLeavingRoot() {
        var h = listOf("Radio")
        for (s in listOf("Channels", "Library", "Radio")) h = ScreenHistory.push(h, s)
        h = ScreenHistory.back(h)
        assertEquals("Library", h.last())
        h = ScreenHistory.back(h)
        assertEquals("Channels", h.last())
        h = ScreenHistory.back(h)
        assertEquals(listOf("Radio"), h)
        assertEquals(h, ScreenHistory.back(h))
        assertEquals(h, ScreenHistory.push(h, "Radio"))
    }

    @Test
    fun satelliteNavigationReturnsWithoutChangingTheRadioRoot() {
        val history = ScreenHistory.push(listOf("Radio"), "Satellites")
        assertEquals(listOf("Radio", "Satellites"), ScreenHistory.sanitize(history))
        assertEquals(listOf("Radio"), ScreenHistory.back(history))
    }

    @Test
    fun historyIsBoundedAndRejectsUnknownScreens() {
        var h = listOf("Radio")
        repeat(100) { h = ScreenHistory.push(h, if (it % 2 == 0) "Library" else "Channels") }
        assertEquals(32, h.size)
        assertEquals("Radio", h.first())
        assertFails { ScreenHistory.push(h, "Settings") }
    }
}
