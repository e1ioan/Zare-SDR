package dev.carpathian.sdr

import dev.carpathian.sdr.core.RadioConfig
import org.junit.Assert.*
import org.junit.Test

class ReceiverRateChoicesTest {
    @Test
    fun rspWideRateStaysVisibleAndMatchesActualStartupEligibility() {
        for (isRsp1b in listOf(false, true)) for (field in listOf(false, true)) {
            val caps = RspSource.capabilitiesFor(isRsp1b, wideFieldTest = field)
            for (hz in
                listOf(
                    117_999_999L,
                    118_000_000L,
                    130_875_000L,
                    137_000_000L,
                    137_000_001L,
                    868_300_000L,
                    1_090_000_000L,
                    2_000_000_000L,
                )) {
                val rates = receiverRateChoices(caps, hz)
                assertEquals(caps.sampleRatesAt(hz), rates.map { it.rate })
                for (choice in rates) {
                    val mode = caps.modeFor(RadioConfig(hz, choice.rate))!!
                    assertEquals(mode.rateLabel(), choice.label)
                    assertEquals(
                        choice.rate,
                        receiverStartConfig(caps, RadioConfig(hz, choice.rate)).sampleRate,
                    )
                }
            }
        }
    }

    @Test
    fun unknownAndOtherReceiversShowOnlyDeclaredRates() {
        assertTrue(receiverRateChoices(null, 130_875_000L).isEmpty())
        val caps = BuiltInRtlSource.CAPABILITIES
        val choices = receiverRateChoices(caps, 130_875_000L)
        assertEquals(
            caps.sampleRatesAt(130_875_000L),
            choices.filter { it.available }.map { it.rate },
        )
    }
}
