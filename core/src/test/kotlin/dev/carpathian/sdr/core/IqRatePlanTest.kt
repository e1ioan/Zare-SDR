package dev.carpathian.sdr.core

import kotlin.test.*
import org.junit.Test

class IqRatePlanTest {
    @Test
    fun feasibilityUsesTheActualClockAndBoundedPhaseBudget() {
        for (rate in RtlCapabilities.rates + listOf(2000000, 5120000)) assertTrue(
            ProcessingRates.vfo(rate)
        )
        assertFalse(ProcessingRates.coarse(1234567))
        assertNull(ProcessingRates.adsb(1800000))
        assertEquals(2048000, ProcessingRates.adsb(2400000))
    }

    @Test
    fun acarsFactorsAndBranchPathsAreProperties() {
        for ((rate, factor) in
            listOf(
                1024000 to 8,
                2000000 to 16,
                2048000 to 16,
                5120000 to 40,
                3000000 to 24,
                6000000 to 48,
            )) {
            assertEquals(factor, IqRatePlan.acarsFactor(rate))
            assertEquals(0, rate % factor)
            assertEquals(rate % 256000 == 0, IqRatePlan.integerDecimable(rate, 256000))
        }
    }

    @Test
    fun twoMegahertzClockRetainsExactCountsPositionsAndDelayRounding() {
        for ((outputs, after, oldDelay) in
            listOf(Triple(2, 164, 23508), Triple(4, 66, 11258), Triple(16, 0, 3008))) {
            val clock = PooledRateClock(2000000, outputs * 16000)
            fun oldThrough(n: Long) = n / 125 * outputs + ((n % 125 + 1) * outputs - 1) / 125
            for (n in 0L..10000L) {
                assertEquals(oldThrough(n), clock.through(n))
                val ordinal = oldThrough(n + 1)
                val fraction = (ordinal % outputs * 125 % outputs).toInt() * 16 / outputs
                val tick = (1L shl 40) + 17 + n
                val expected = 2 * tick + Math.floorDiv(fraction - oldDelay + 4, 8)
                assertEquals(expected, clock.correctedTwice(tick, (1L shl 40) + 17, after))
                val observed = n / outputs * 125 + n % outputs * 125 / outputs - 1
                assertEquals(observed.toInt(), clock.offset(n, 0))
            }
        }
    }

    @Test
    fun additionalRateClocksUseExactFractionalOriginalSamples() {
        for (input in listOf(3000000, 6000000)) for (output in listOf(32000, 64000, 256000)) {
            val clock = PooledRateClock(input, output)
            for (ordinal in 1L..4096L) {
                val position = ordinal * input / output - 1
                assertEquals(position.toInt(), clock.offset(ordinal, 0))
                assertEquals(ordinal, clock.through(position + 1))
                assertEquals(ordinal - 1, clock.through(position))
            }
        }
    }

    @Test
    fun acarsPcmGridKeepsExistingRatesAndHandlesFractionalExtensions() {
        for (rate in listOf(1024000, 2000000, 2048000, 5120000, 3000000, 6000000)) {
            for (n in 0L..4096L) {
                assertEquals(n * rate / 64000, IqRatePlan.samplesForOutput(n, rate, 64000))
                assertEquals(
                    (n * rate + 63999) / 64000,
                    IqRatePlan.samplesForOutput(n, rate, 64000, true),
                )
            }
        }
        assertFailsWith<ArithmeticException> {
            IqRatePlan.samplesForOutput(Long.MAX_VALUE, 6000000, 64000)
        }
    }
}
