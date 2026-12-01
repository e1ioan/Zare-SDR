package dev.carpathian.sdr

import dev.carpathian.sdr.core.*
import org.junit.Assert.*
import org.junit.Test

class ReceiverStartPolicyTest {
    @Test
    fun rtlSettingsBecomeNativeRspSettingsWithoutChangingFrequency() {
        for (rate in listOf(1024000, 1800000)) {
            val actual =
                receiverStartConfig(RspSource.CAPABILITIES, RadioConfig(438475000, rate, 14))
            assertEquals(RadioConfig(438475000, 2000000, null), actual)
        }
    }

    @Test
    fun validExplicitRateWinsAndQualificationIsFrequencySpecific() {
        val rtl = RadioConfig(146520000, 2048000, 14)
        assertSame(rtl, receiverStartConfig(BuiltInRtlSource.CAPABILITIES, rtl, 1024000))
        val wide = RadioConfig(131725000, 5120000)
        assertSame(wide, receiverStartConfig(RspSource.CAPABILITIES, wide, 2000000))
        val microwave = wide.copy(frequencyHz = 1_090_000_000)
        for (isRsp1b in listOf(false, true)) {
            val shipped = RspSource.capabilitiesFor(isRsp1b, wideFieldTest = false)
            val field = RspSource.capabilitiesFor(isRsp1b, wideFieldTest = true)
            val qualified = shipped.sampleRatesAt(microwave.frequencyHz)
            assertEquals(
                if (5_120_000 in qualified) 5_120_000 else 2_000_000,
                receiverStartConfig(shipped, microwave, 5_120_000).sampleRate,
            )
            assertSame(microwave, receiverStartConfig(field, microwave, 2_000_000))
        }
    }

    @Test
    fun rspRateReturningToRtlUsesRememberedValidRateOrCapabilitiesDefault() {
        val previous = RadioConfig(146520000, 2000000)
        assertEquals(
            2048000,
            receiverStartConfig(BuiltInRtlSource.CAPABILITIES, previous, 2048000).sampleRate,
        )
        assertEquals(
            1024000,
            receiverStartConfig(BuiltInRtlSource.CAPABILITIES, previous, 5120000).sampleRate,
        )
    }

    @Test
    fun arbitraryFutureHardwareRatesNeedNoDeviceSpecificBranch() {
        val caps = Capabilities("Fixture receiver", sampleRates = setOf(3000000, 6000000))
        assertEquals(3000000, receiverStartConfig(caps, RadioConfig()).sampleRate)
        assertEquals(6000000, receiverStartConfig(caps, RadioConfig(), 6000000).sampleRate)
    }

    @Test
    fun replayAndTestClocksAreNeverRelabelled() {
        val original = RadioConfig(100000000, 3000000, 14)
        for (kind in listOf(SourceKind.REPLAY, SourceKind.SYNTHETIC)) {
            assertSame(
                original,
                receiverStartConfig(
                    BuiltInRtlSource.CAPABILITIES.copy(kind = kind),
                    original,
                    1024000,
                ),
            )
        }
    }

    @Test
    fun unsupportedFrequencyOrGainStillFailsRatherThanGuessing() {
        assertThrows(IllegalArgumentException::class.java) {
            receiverStartConfig(BuiltInRtlSource.CAPABILITIES, RadioConfig(1000, 2000000))
        }
        assertThrows(IllegalArgumentException::class.java) {
            receiverStartConfig(
                BuiltInRtlSource.CAPABILITIES.copy(gain = GainCapabilities.Indexed(2)),
                RadioConfig(gainIndex = 14),
            )
        }
    }
}
