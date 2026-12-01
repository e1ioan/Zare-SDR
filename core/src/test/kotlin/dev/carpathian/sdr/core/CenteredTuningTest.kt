package dev.carpathian.sdr.core

import kotlin.test.*
import org.junit.Test

class CenteredTuningTest {
    @Test
    fun fullSpanRequiresHardwareCenterWhileZoomAllowsDigitalTuning() {
        assertTrue(CenteredTuning.fits(0, 1024000, 1f))
        assertFalse(CenteredTuning.fits(10000, 1024000, 1f))
        assertTrue(CenteredTuning.fits(100000, 1024000, 2f))
        assertFalse(CenteredTuning.fits(500000, 1024000, 16f))
    }

    @Test
    fun leavingFocusContextKeepsAReplayOffsetVisibleAndPreservesAnAlreadyUsefulZoom() {
        for (offset in listOf(21_000, -21_000, 180_000)) {
            val zoom = CenteredTuning.fitZoom(1f, offset, 1_024_000)
            assertTrue(CenteredTuning.fits(offset.toLong(), 1_024_000, zoom))
            assertEquals(4f, CenteredTuning.fitZoom(4f, offset, 1_024_000))
        }
        assertEquals(1f, CenteredTuning.fitZoom(1f, 0, 1_024_000))
        assertEquals(16f, CenteredTuning.fitZoom(1f, 512_000, 1_024_000))
    }
}
