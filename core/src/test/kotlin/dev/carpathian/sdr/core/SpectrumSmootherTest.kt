package dev.carpathian.sdr.core

import kotlin.test.*
import org.junit.Test

class SpectrumSmootherTest {
    @Test
    fun averagesPowerWithoutSpreadingNarrowPeaks() {
        val smoother = SpectrumSmoother()
        val bins = floatArrayOf(-100f, -20f, -100f)
        assertContentEquals(bins, smoother.process(bins, 0, 100_000_000))
        val decayed = smoother.process(floatArrayOf(-100f, -100f, -100f), 50_000_000, 100_000_000)
        assertEquals(
            -21.54902f,
            decayed[1],
            0.001f,
        ) // 70% old power remains at 50 ms, not dB interpolation
        assertEquals(-100f, decayed[0], 0.001f)
        assertEquals(-100f, decayed[2], 0.001f)
        assertContentEquals(floatArrayOf(-100f, -20f, -100f), bins) // input is immutable
    }

    @Test
    fun resetsAfterRetuneGapOrTimeReversalAndDoesNotInventMissingData() {
        val smoother = SpectrumSmoother()
        smoother.process(floatArrayOf(-10f), 0, 100)
        assertEquals(-90f, smoother.process(floatArrayOf(-90f), 50_000_000, 200)[0])
        assertTrue(smoother.process(floatArrayOf(Float.NaN), 100_000_000, 200)[0].isNaN())
        assertEquals(-30f, smoother.process(floatArrayOf(-30f), 150_000_000, 200)[0])
        assertEquals(-80f, smoother.process(floatArrayOf(-80f), 900_000_000, 200)[0])
        assertEquals(-70f, smoother.process(floatArrayOf(-70f), 0, 200)[0])
    }

    @Test
    fun smoothingDependsOnElapsedSampleTimeRatherThanFrameCount() {
        fun decay(times: List<Long>): Float {
            val smoother = SpectrumSmoother()
            smoother.process(floatArrayOf(-20f), 0, 100)
            return times.map { smoother.process(floatArrayOf(-100f), it, 100)[0] }.last()
        }
        assertEquals(
            decay(listOf(180_000_000)),
            decay(listOf(60_000_000, 120_000_000, 180_000_000)),
            0.001f,
        )
    }
}
