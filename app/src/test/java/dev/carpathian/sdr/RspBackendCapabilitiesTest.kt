package dev.carpathian.sdr

import dev.carpathian.sdr.core.Capabilities
import dev.carpathian.sdr.core.DemodMode
import dev.carpathian.sdr.core.DeviceControl
import dev.carpathian.sdr.core.FrequencyInput
import dev.carpathian.sdr.core.RadioConfig
import dev.carpathian.sdr.core.SampleFormat
import dev.carpathian.sdr.core.TuningGrid
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test

class RspBackendCapabilitiesTest {
    private val caps = RspSource.capabilitiesFor(isRsp1b = false, wideFieldTest = false)

    @Test
    fun rsp1bSupportedProfileUsesItsOwnBandLimitsAndWideAirbandRate() {
        val b = RspSource.capabilitiesFor(isRsp1b = true, wideFieldTest = false)
        assertEquals("RSP1B", b.name)
        assertEquals(SampleFormat.CS16_LE, b.sampleFormat)
        assertEquals(expectedRspRates(b, 90_000_000), b.sampleRatesAt(90_000_000))
        assertEquals(expectedRspRates(b, 145_800_000), b.sampleRatesAt(145_800_000))
        assertEquals(expectedRspRates(b, 130_875_000), b.sampleRatesAt(130_875_000))
        assertEquals(1_000L..2_000_000_000L, b.frequencyRangeHz)
        val fm = RadioConfig(90_000_000, 2_000_000)
        assertEquals(1_536_000, b.modeFor(fm)?.tunerFilterBandwidthHz)
        assertEquals(
            DeviceControl.Fixed(RspSource.BIAS_T_CONTROL, "Bias-T", "Off"),
            b.controls(fm).filterIsInstance<DeviceControl.Fixed>().single {
                it.id == RspSource.BIAS_T_CONTROL
            },
        )
        for ((hz, maxLna) in
            listOf(
                1_000L to 6,
                49_999_999L to 6,
                50_000_000L to 9,
                999_999_999L to 9,
                1_000_000_000L to 8,
                2_000_000_000L to 8,
            )) {
            val config = RadioConfig(hz, 2_000_000)
            val gains = RspSource.Gains(maxLna, 20)
            assertEquals(
                listOf(0..maxLna, 20..59, 0..1),
                b.controls(config).filterIsInstance<DeviceControl.IntegerDeviceControl>().map {
                    it.values
                },
            )
            assertEquals(gains, RspSource.clampGains(config, RspSource.Gains(9, 20), b))
            RspSource.validateSettings(config, gains, b)
            assertThrows(IllegalArgumentException::class.java) {
                RspSource.validateSettings(config, gains.copy(lnaState = maxLna + 1), b)
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            RspSource.validateSettings(fm, RspSource.Gains(3, 60), b)
        }
        checkWideMode(b, fm.frequencyHz)
    }

    @Test
    fun rsp1bWideProfileMatchesRsp1aAirbandBoundsAndGainControls() {
        val b = RspSource.capabilitiesFor(isRsp1b = true, wideFieldTest = false)
        for (center in listOf(118_000_000L, 130_875_000L, 137_000_000L)) {
            val config = RadioConfig(center, 5_120_000)
            assertEquals(expectedRspRates(b, center), b.sampleRatesAt(center))
            assertEquals(5_000_000, b.modeFor(config)?.tunerFilterBandwidthHz)
            assertEquals(caps.controls(config), b.controls(config))
            RspSource.validateSettings(config, RspSource.Gains(9, 20), b)
            RspSource.validateSettings(config, RspSource.Gains(0, 59), b)
            assertSame(config, receiverStartConfig(b, config))
            assertThrows(IllegalArgumentException::class.java) {
                RspSource.validateSettings(config, RspSource.Gains(10, 50), b)
            }
        }
        for (center in listOf(117_999_999L, 137_000_001L, 438_475_000L)) {
            val config = RadioConfig(center, 5_120_000)
            assertEquals(expectedRspRates(b, center), b.sampleRatesAt(center))
            checkWideMode(b, config.frequencyHz)
        }
    }

    @Test
    fun advertisesActualRatesAndFilterAtEachCenter() {
        assertEquals(SampleFormat.CS16_LE, caps.sampleFormat)
        assertEquals(expectedRspRates(caps, 92_500_000), caps.sampleRatesAt(92_500_000))
        assertEquals(expectedRspRates(caps, 130_875_000), caps.sampleRatesAt(130_875_000))
        assertEquals(expectedRspRates(caps, 438_475_000), caps.sampleRatesAt(438_475_000))
        assertEquals(expectedRspRates(caps, 1_090_000_000), caps.sampleRatesAt(1_090_000_000))
        assertEquals(
            1_536_000,
            caps.modeFor(RadioConfig(92_500_000, 2_000_000))?.tunerFilterBandwidthHz,
        )
        assertEquals(
            5_000_000,
            caps.modeFor(RadioConfig(130_875_000, 5_120_000))?.tunerFilterBandwidthHz,
        )
    }

    @Test
    fun validatesGainLimitsAgainstProposedCenter() {
        for ((center, maxLna) in
            listOf(59_999_999L to 6, 60_000_000L to 9, 999_999_999L to 9, 1_000_000_000L to 8)) {
            val config = RadioConfig(center, 2_000_000)
            val mode = checkNotNull(caps.modeFor(config))
            assertEquals(
                0..maxLna,
                mode.integerControls.first { it.id == RspSource.LNA_CONTROL }.values,
            )
            assertEquals(
                DeviceControl.Fixed(RspSource.BIAS_T_CONTROL, "Bias-T", "Off"),
                mode.fixedControls.single { it.id == RspSource.BIAS_T_CONTROL },
            )
            RspSource.validateSettings(config, RspSource.Gains(maxLna, 20))
            RspSource.validateSettings(config, RspSource.Gains(0, 59))
            assertThrows(IllegalArgumentException::class.java) {
                RspSource.validateSettings(config, RspSource.Gains(maxLna + 1, 50))
            }
            assertThrows(IllegalArgumentException::class.java) {
                RspSource.validateSettings(config, RspSource.Gains(3, 60))
            }
        }
        checkWideMode(caps, 92_500_000)
    }

    private fun checkWideMode(model: Capabilities, center: Long) {
        val wide = RadioConfig(center, 5_120_000)
        val supported = wide.sampleRate in expectedRspRates(model, center)
        if (supported) RspSource.validateSettings(wide, RspSource.Gains(), model)
        else
            assertThrows(IllegalArgumentException::class.java) {
                RspSource.validateSettings(wide, RspSource.Gains(), model)
            }
        assertEquals(
            if (supported) wide else wide.copy(sampleRate = 2_000_000),
            receiverStartConfig(model, wide.copy(gainIndex = 14)),
        )
    }

    @Test
    fun radioEntryAndTuningUseTheConnectedSourceRange() {
        val range = RadioState(running = true, sourceCapabilities = caps).tuningRangeHz
        assertEquals(1_000L, FrequencyInput.parseMhz("0.001", range))
        assertEquals(2_000_000_000L, FrequencyInput.parseMhz("2000", range))
        assertEquals(
            14_200_000L,
            TuningGrid.snap(14_200_451L, 1_000L, DemodMode.USB, rangeHz = range),
        )
        assertEquals(14_199_000L, TuningGrid.stepped(14_200_000L, -1, 1_000L, DemodMode.USB, range))
        assertEquals(1_000L, FrequencyInput.parseMhz("0.001"))
        val rtlRange =
            RtlDeviceProfiles.capabilities(RtlDeviceIdentity("", "", "", 5), 29).frequencyRangeHz
        assertThrows(IllegalArgumentException::class.java) {
            FrequencyInput.parseMhz("0.001", rtlRange)
        }
    }

    @Test
    fun clampsOnlyLnaToTheNearestStateForTheRetunedBand() {
        val gains = RspSource.Gains(9, 37)
        val belowVhf = RadioConfig(59_999_999, 2_000_000)
        val vhf = RadioConfig(60_000_000, 2_000_000)
        val microwave = RadioConfig(1_000_000_000, 2_000_000)
        assertEquals(gains.copy(lnaState = 6), RspSource.clampGains(belowVhf, gains))
        assertEquals(gains.copy(lnaState = 8), RspSource.clampGains(microwave, gains))
        assertEquals(gains.copy(lnaState = 6), RspSource.clampGains(vhf, gains.copy(lnaState = 6)))
        val controls =
            caps.controls(belowVhf).filterIsInstance<DeviceControl.IntegerDeviceControl>()
        assertEquals(listOf(0..6, 20..59, 0..1), controls.map { it.values })
    }

    @Test
    fun autoIfIsOptInAndRetainedAcrossBandChanges() {
        for (profile in listOf(caps, RspSource.RSP1B_CAPABILITIES)) {
            val config = RadioConfig(130_875_000, 5_120_000)
            val auto =
                profile
                    .controls(config)
                    .filterIsInstance<DeviceControl.IntegerDeviceControl>()
                    .single { it.id == RspSource.AUTO_IF_CONTROL }
            assertEquals(0, auto.defaultValue)
            assertEquals(true, auto.toggle)
            val gains = RspSource.Gains(9, 37, true)
            RspSource.validateSettings(config, gains, profile)
            assertEquals(
                gains.copy(lnaState = 6),
                RspSource.clampGains(RadioConfig(14_200_000, 2_000_000), gains, profile),
            )
        }
        assertEquals(false, RspSource.Gains().autoIf)
    }
}
