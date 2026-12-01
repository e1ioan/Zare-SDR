package dev.carpathian.sdr

import org.junit.Assert.*
import org.junit.Test

class SsdvPresentationTest {
    @Test
    fun newImageReopensDismissedOrMinimizedButKeepsFullscreen() {
        for (previous in DecoderWindow.entries) assertEquals(
            if (previous == DecoderWindow.MAXIMIZED) previous else DecoderWindow.WINDOW,
            LiveImageWindowPolicy.detected(previous),
        )
    }

    @Test
    fun mcuProgressDoesNotClaimCompletionOrInventTotalMissing() {
        val m = LongArray(18)
        m[1] = 7
        m[4] = 3
        m[5] = 2
        m[6] = -1
        m[16] = 9
        m[17] = 10
        val header = ssdvHeader("ZARE", m)
        assertTrue(header.contains("3 received / 2 observed gaps"))
        assertTrue(header.contains("~90%"))
        assertFalse(header.contains("Complete"))
        m[10] = 2
        assertTrue(ssdvHeader("ZARE", m).contains("100% · Complete"))
    }
}
