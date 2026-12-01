package dev.carpathian.sdr

import dev.carpathian.sdr.core.*
import org.junit.Assert.*
import org.junit.Test

class BandTuningTest {
    private val band = KnownBands.defaults.first()
    private val memory =
        SavedRadioSession(
            StationPreset(
                "last",
                "FM",
                RadioConfig(101_300_000, 1_024_000, 14),
                band.receiver,
                zoom = 4f,
                step = 50_000,
            ),
            autoLevel = false,
            range = 60f,
            snap = false,
            zone = "Porto",
            channel = "FM station",
        )
    private val current =
        SavedRadioSession(
            StationPreset(
                "last",
                "Airband",
                RadioConfig(125_000_000, 2_000_000),
                ReceiverSettings(DemodMode.AM),
            )
        )

    @Test
    fun rtlBandMemoryTunesLiveRspAndRestoresTheViewWithoutRestarting() {
        val caps = RspSource.CAPABILITIES
        val state =
            RadioState(running = true, config = current.preset.radio, sourceCapabilities = caps)
        val saved = band.tuningSession(current, memory, caps)
        val expected = memory.preset.copy(radio = RadioConfig(101_300_000, 2_000_000))
        assertEquals(memory.copy(preset = expected), saved)
        val tunes = mutableListOf<Long>()
        val views = mutableListOf<StationPreset>()
        ReceiverPresetActions(
                tune = { hz, force ->
                    assertTrue(force)
                    tunes.add(hz)
                },
                applyView = { views.add(it) },
                pending = { fail("Unexpected pending restart") },
                stop = { fail("Unexpected stop") },
                launch = { fail("Unexpected restart") },
            )
            .restore(state, saved.preset, "Restoring band")
        assertEquals(listOf(101_300_000L), tunes)
        assertEquals(listOf(expected), views)
    }

    @Test
    fun rspBandMemoryUsesRunningRtlRateWhenItsSavedRateIsUnavailable() {
        val rsp =
            memory.copy(preset = memory.preset.copy(radio = RadioConfig(101_300_000, 2_000_000)))
        val rtl =
            current.copy(preset = current.preset.copy(radio = RadioConfig(125_000_000, 2_400_000)))
        assertEquals(
            RadioConfig(101_300_000, 2_400_000),
            band.tuningSession(rtl, rsp, BuiltInRtlSource.CAPABILITIES).preset.radio,
        )
    }

    @Test
    fun compatibleMemoryKeepsItsOwnRateAndGainAndStoppedDraftRemainsPortable() {
        assertEquals(memory, band.tuningSession(current, memory, BuiltInRtlSource.CAPABILITIES))
        assertEquals(memory, band.tuningSession(current, memory, null))
    }

    @Test
    fun tunerWithFewerGainStepsKeepsItsLiveGain() {
        val caps =
            Capabilities(
                "Four steps",
                sampleRates = setOf(1_024_000),
                gain = GainCapabilities.Indexed(4),
            )
        val active =
            current.copy(
                preset = current.preset.copy(radio = RadioConfig(125_000_000, 1_024_000, 2))
            )
        assertEquals(
            memory.preset.radio.copy(gainIndex = 2),
            band.tuningSession(active, memory, caps).preset.radio,
        )
    }

    @Test
    fun unavailableMemoryFrequencyUsesTheBandEntryAndClearsUnrelatedChannelIdentity() {
        val caps =
            Capabilities(
                "Limited range",
                sampleRates = setOf(3_000_000),
                frequencyRangeHz = band.entryHz..band.entryHz,
            )
        val defaults = band.tuningSession(current, null, caps)
        assertEquals(RadioConfig(band.entryHz, 3_000_000), defaults.preset.radio)
        assertEquals(band.receiver, defaults.preset.receiver)
        assertEquals(band.stepHz, defaults.preset.step)
        assertEquals(1f, defaults.preset.zoom, 0f)
        assertNull(defaults.channel)
        assertEquals(defaults, band.tuningSession(current, memory, caps))
        assertThrows(IllegalArgumentException::class.java) {
            band.tuningSession(
                current,
                memory,
                caps.copy(frequencyRangeHz = 144_000_000L..146_000_000L),
            )
        }
    }

    @Test
    fun crossingKeepsManualFrequencyAndSkipsIncompatibleAcquisitionSettings() {
        val saved =
            band.tuningSession(
                current,
                memory,
                RspSource.CAPABILITIES,
                manualFrequencyHz = 99_700_000,
            )
        assertEquals(RadioConfig(99_700_000, 2_000_000), saved.preset.radio)
        assertEquals(memory.preset.step, saved.preset.step)
    }
}
