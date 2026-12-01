package dev.carpathian.sdr.core

import kotlin.test.*

class StepDefaultsTest {
    @Test
    fun airAndMarineHaveTheirOwnDefaultSteps() {
        assertEquals(25000L, StepDefaults.forReceiver(125000000, DemodMode.AM))
        assertEquals(25000L, StepDefaults.forReceiver(156800000, DemodMode.NFM))
        assertEquals(12500L, StepDefaults.forReceiver(446006250, DemodMode.NFM))
        assertEquals(100000L, StepDefaults.forReceiver(100000000, DemodMode.WFM))
    }

    @Test
    fun fineVoiceModesRemainIndependentOfBandChannelSpacing() {
        assertEquals(100L, StepDefaults.forReceiver(125000000, DemodMode.USB))
        assertEquals(1000L, StepDefaults.forReceiver(7000000, DemodMode.AM))
    }
}
