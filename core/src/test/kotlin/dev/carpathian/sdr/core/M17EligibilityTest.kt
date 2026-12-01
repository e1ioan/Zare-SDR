package dev.carpathian.sdr.core

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class M17EligibilityTest {
    @Test
    fun inclusiveChannelEdgesAtSmallestClock() {
        val signal = DecoderSignal(430000000L, 430000000L, 250000, 160000, DemodMode.NFM)
        for (sign in listOf(-1, 1)) {
            fun eligible(distance: Int) =
                DecoderEligibility.match(
                        "M17",
                        signal.copy(listening = signal.center + sign * distance),
                    )
                    .eligible
            assertTrue(eligible(75500))
            assertFalse(eligible(75501))
        }
        assertFalse(DecoderEligibility.match("M17", signal.copy(audioOnly = true)).eligible)
        assertFalse(ProcessingRates.m17(32000))
    }
}
