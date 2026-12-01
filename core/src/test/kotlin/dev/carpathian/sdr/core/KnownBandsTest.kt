package dev.carpathian.sdr.core

import kotlin.test.*
import org.junit.Test

class KnownBandsTest {
    @Test
    fun everyVisibleGuideHasOneUsableShortcutWithOpenAudioDefaults() {
        assertEquals(SpectrumGuide.bands, KnownBands.shortcuts.map { it.band })
        assertEquals(
            KnownBands.shortcuts.size,
            KnownBands.shortcuts.map { it.band }.distinct().size,
        )
        KnownBands.shortcuts.forEach {
            assertTrue(it.entryHz in it.band.low..it.band.high)
            assertTrue(it.entryHz in 24_000_000..1_766_000_000)
            assertFalse(it.receiver.squelchEnabled)
            assertTrue(it.receiver.bandwidthHz <= 200000)
        }
        assertEquals(
            DemodMode.AM,
            KnownBands.shortcuts.single { it.band.low == 117975000L }.receiver.mode,
        )
        val pmr = KnownBands.shortcuts.single { it.band.low == 446000000L }
        assertEquals(446006250L, pmr.entryHz)
        assertEquals(12500, pmr.receiver.bandwidthHz)
        assertEquals(12500L, pmr.stepHz)
        assertEquals(DemodMode.WFM, KnownBands.shortcuts.first().receiver.mode)
    }

    @Test
    fun fractionalKilohertzStepsRemainExactInLabels() {
        assertEquals("100 Hz", KnownBands.stepLabel(100))
        assertEquals("1 kHz", KnownBands.stepLabel(1000))
        assertEquals("12.5 kHz", KnownBands.stepLabel(12500))
        assertEquals("6.25 kHz", KnownBands.stepLabel(6250))
        assertEquals("8.333 kHz", KnownBands.stepLabel(8333))
        assertEquals("1.001 kHz", KnownBands.stepLabel(1001))
    }
}
