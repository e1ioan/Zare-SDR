package dev.carpathian.sdr.core.foxhunt

import org.junit.Assert.*
import org.junit.Test

class FoxHuntSignalTest {
    private val ms = 1_000_000L

    @Test
    fun trendNeedsTwoSecondsAndResetsAcrossGaps() {
        val t = LevelTrend()
        for (i in 0..30) t.add(LevelSample(i * 50 * ms, -70f))
        assertNull(t.changeDb())
        for (i in 31..60) t.add(LevelSample(i * 50 * ms, -66f))
        assertEquals(4f, t.changeDb()!!, 0.01f)
        assertEquals(-66f, t.current()!!, 0.01f)
        t.add(LevelSample(61 * 50 * ms + 500 * ms, -60f))
        assertNull(t.changeDb())
    }

    @Test
    fun toneIsBoundedAndRisesWithLevel() {
        val low = FoxTone.pitchHz(-90f, -90f, -40f)
        val mid = FoxTone.pitchHz(-65f, -90f, -40f)
        val high = FoxTone.pitchHz(-10f, -90f, -40f)
        assertEquals(FoxTone.LOW_HZ, low, 1e-6)
        assertEquals(FoxTone.HIGH_HZ, high, 1e-6)
        assertTrue(mid > low && mid < high)
        assertEquals(FoxTone.LOW_HZ, FoxTone.pitchHz(Float.NaN, -90f, -40f), 1e-6)
    }

    private fun feed(d: OverloadDetector, from: Long, toMs: Long, level: (Long) -> Float): OverloadState {
        var s = d.state
        var t = from
        while (t <= toMs) {
            s = d.add(LevelSample(t * ms, level(t)))
            t += 50
        }
        return s
    }

    @Test
    fun flatWeakCarrierIsNeverOverload() {
        assertEquals(OverloadState.NONE, feed(OverloadDetector(), 0, 5000) { -70f })
    }

    @Test
    fun sustainedFlatNearCeilingIsOnlyPossibleAndReleasesWithHysteresis() {
        val d = OverloadDetector()
        assertEquals(OverloadState.NONE, feed(d, 0, 1000) { -8f })
        assertEquals(OverloadState.POSSIBLE, feed(d, 1050, 2600) { -8f })
        assertEquals(OverloadState.POSSIBLE, feed(d, 2650, 3000) { -14f })
        assertEquals(OverloadState.POSSIBLE, feed(d, 3050, 3500) { -20f })
        assertEquals(OverloadState.NONE, feed(d, 3550, 4200) { -20f })
    }

    @Test
    fun fluctuatingStrongSignalAndGapsDoNotTrigger() {
        val d = OverloadDetector()
        assertEquals(OverloadState.NONE, feed(d, 0, 4000) { t -> if ((t / 50) % 2 == 0L) -6f else -14f })
        val g = OverloadDetector()
        feed(g, 0, 1500) { -8f }
        // A gap discards the dwell, so the plateau must be re-established.
        assertEquals(OverloadState.NONE, feed(g, 2500, 3500) { -8f })
    }

    @Test
    fun staleClippingReportsCannotHoldOverloadAfterTheSignalFalls() {
        val detector = OverloadDetector()
        for (t in 0L..2200L step 50L) {
            detector.addClipping(t * ms, 0.05)
            detector.add(LevelSample(t * ms, -30f))
        }
        assertEquals(OverloadState.CONFIRMED, detector.state)
        assertEquals(OverloadState.NONE, feed(detector, 2250, 7000) { -70f })
    }

    @Test
    fun clippingReportTwentyMillisecondsAfterItsLevelConfirmsOverload() {
        val detector = OverloadDetector()
        for (t in 0L..2200L step 50L) {
            detector.addClipping((t + 20) * ms, 0.05)
            detector.add(LevelSample(t * ms, -30f))
        }
        assertEquals(OverloadState.CONFIRMED, detector.state)
    }

    @Test
    fun clippingReportsAheadBeyondTheAllowedGapCannotConfirm() {
        val detector = OverloadDetector(maxGapNanos = 300 * ms)
        for (t in 0L..2200L step 50L) {
            detector.addClipping((t + 301) * ms, 0.05)
            detector.add(LevelSample(t * ms, -30f))
        }
        assertEquals(OverloadState.NONE, detector.state)
    }

    @Test
    fun sustainedClippingConfirms() {
        val d = OverloadDetector()
        var t = 0L
        while (t <= 2200) {
            d.addClipping(t * ms, 0.05)
            d.add(LevelSample(t * ms, -30f))
            t += 50
        }
        assertEquals(OverloadState.CONFIRMED, d.state)
    }
}
