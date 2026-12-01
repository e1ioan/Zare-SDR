package dev.carpathian.sdr.core

import kotlin.test.*
import org.junit.Test

class StationPresetTest {
    @Test
    fun savedRatesAreDeviceIndependentButAcquisitionUsesCapabilities() {
        for (rate in listOf(1_024_000, 2_048_000, 2_000_000, 5_120_000, 3_000_000)) {
            val radio = RadioConfig(130_875_000, rate)
            val preset =
                StationPreset("rsp", "Airband", radio, ReceiverSettings(mode = DemodMode.AM))
            assertEquals(
                preset,
                StationPresets.decode(StationPresets.encode(listOf(preset))).single(),
            )
            val channel =
                Channel("rsp", "Airband", radio.frequencyHz, DemodMode.AM, 10000, sampleRate = rate)
            assertEquals(rate, channel.resolve(preset).radio.sampleRate)
            val rtl = RtlTcpSource(12345)
            if (rate !in rtl.capabilities.sampleRates)
                assertFailsWith<IllegalArgumentException> { rtl.capabilities.validate(radio) }
            rtl.close()
        }
        assertFailsWith<IllegalArgumentException> { RadioConfig(sampleRate = 0) }
        assertFailsWith<IllegalArgumentException> {
            Channel("bad", "Bad", 100000000, DemodMode.WFM, 200000, sampleRate = -1)
        }
    }

    @Test
    fun fullSettingsRoundTripAndMalformedData() {
        val s =
            StationPreset(
                "id",
                "Știri · Porto",
                RadioConfig(144300000, 2048000, 4),
                ReceiverSettings(DemodMode.USB, 25000, true, -41, 6000, false, 2400),
                .7f,
                true,
                8f,
                -88f,
                false,
                100,
                true,
            )
        val encoded = StationPresets.encode(listOf(s))
        assertEquals(listOf(s), StationPresets.decode(encoded))
        assertFails { StationPresets.decode(encoded.dropLast(8)) }
        assertFails { StationPresets.encode(listOf(s, s)) }
    }

    @Test
    fun gridAnchorsToAbsoluteFrequenciesAndBoundsDensity() {
        val a = SpectrumGuide.ticks(90000000.0, 91024000.0, 100)
        val b = SpectrumGuide.ticks(90000100.0, 91024100.0, 100)
        assertTrue(a.size <= 12)
        assertEquals(a.drop(1), b)
        assertTrue(a.all { it % 200000 == 0L })
        assertTrue(SpectrumGuide.ticks(100000000.0, 100000600.0, 100000).size >= 3)
        assertTrue(
            SpectrumGuide.ticks(100000000.0, 100000600.0, 100).zipWithNext().all {
                it.second - it.first == 100L
            }
        )
    }
}
