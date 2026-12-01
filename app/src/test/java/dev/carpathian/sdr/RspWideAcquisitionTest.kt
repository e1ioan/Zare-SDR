package dev.carpathian.sdr

import dev.carpathian.sdr.core.RadioConfig
import dev.carpathian.sdr.core.SampleFormat
import org.junit.Assert.*
import org.junit.Test

class RspWideAcquisitionTest {
    @Test
    fun fieldBuildCoversEveryCenterOnceAtEachRateWithModelSpecificGains() {
        for (isRsp1b in listOf(false, true)) {
            val caps = RspSource.capabilitiesFor(isRsp1b, wideFieldTest = true)
            val midStart = if (isRsp1b) 50_000_000L else 60_000_000L
            assertEquals(1_000L..2_000_000_000L, caps.frequencyRangeHz)
            assertEquals(SampleFormat.CS16_LE, caps.sampleFormat)
            assertTrue(caps.hardwareLossCounter)
            for ((rate, bandwidth) in mapOf(5_120_000 to 5_000_000, 2_000_000 to 1_536_000)) {
                val modes =
                    caps.qualifiedModes.filter { it.sampleRate == rate }.sortedBy {
                        it.frequencyRangeHz.first
                    }
                var next = caps.frequencyRangeHz.first
                for (mode in modes) {
                    assertEquals(next, mode.frequencyRangeHz.first)
                    assertEquals(bandwidth, mode.tunerFilterBandwidthHz)
                    for (hz in listOf(mode.frequencyRangeHz.first, mode.frequencyRangeHz.last)) {
                        val rf = RadioConfig(hz, rate)
                        val top = if (hz < midStart) 6 else if (hz < 1_000_000_000L) 9 else 8
                        assertSame(mode, caps.modeFor(rf))
                        assertEquals(expectedRspRates(caps, hz, wideField = true), caps.sampleRatesAt(hz))
                        assertEquals(
                            listOf(0..top, 20..59, 0..1),
                            mode.integerControls.map { it.values },
                        )
                        val bias = mode.fixedControls.single { it.id == RspSource.BIAS_T_CONTROL }
                        assertEquals("Off", bias.value)
                        RspSource.validateSettings(rf, RspSource.Gains(top, 20, true), caps)
                        RspSource.validateSettings(rf, RspSource.Gains(0, 59), caps)
                        assertThrows(IllegalArgumentException::class.java) {
                            RspSource.validateSettings(rf, RspSource.Gains(top + 1, 50), caps)
                        }
                    }
                    next = mode.frequencyRangeHz.last + 1
                }
                assertEquals(caps.frequencyRangeHz.last + 1, next)
            }
            val microwave = RadioConfig(1_090_000_000, 5_120_000)
            assertEquals(5_000_000, caps.modeFor(microwave)?.tunerFilterBandwidthHz)
            assertSame(microwave, receiverStartConfig(caps, microwave))
            assertEquals(
                RspSource.Gains(8, 37, true),
                RspSource.clampGains(microwave, RspSource.Gains(9, 37, true), caps),
            )
            val fromOtherReceiver = microwave.copy(sampleRate = 1_800_000)
            assertEquals(2_000_000, receiverStartConfig(caps, fromOtherReceiver).sampleRate)
            for (hz in listOf(999L, 2_000_000_001L)) assertTrue(caps.sampleRatesAt(hz).isEmpty())
        }
    }

    @Test
    fun firstBlockMustAgreeWithAcquisitionAndDeliveredClockCenterAndFilter() {
        for (isRsp1b in listOf(false, true)) {
            val caps = RspSource.capabilitiesFor(isRsp1b, wideFieldTest = true)
            for ((rate, filter) in mapOf(2_000_000 to 1_536_000L, 5_120_000 to 5_000_000L)) {
                val rf = RadioConfig(1_090_000_000, rate)
                val metadata = LongArray(34)
                metadata[3] = rate.toLong()
                metadata[4] = rate.toLong()
                metadata[18] = rf.frequencyHz
                metadata[33] = filter
                RspSource.checkProgrammedMode(rf, caps, metadata)
                for (slot in listOf(3, 4, 18, 33)) {
                    val wrong = metadata.copyOf()
                    wrong[slot]--
                    assertThrows(IllegalStateException::class.java) {
                        RspSource.checkProgrammedMode(rf, caps, wrong)
                    }
                }
            }
        }
    }

    @Test
    fun normalSourceUsesThisBuildsCapabilityPolicy() {
        val models = listOf(false to RspSource.CAPABILITIES, true to RspSource.RSP1B_CAPABILITIES)
        for ((isRsp1b, caps) in models) {
            val built = RspSource.capabilitiesFor(isRsp1b, BuildConfig.RSP_WIDE_FIELD_TEST)
            assertEquals(built.qualifiedModes, caps.qualifiedModes)
            assertEquals("Experimental ${caps.name}", caps.ratePreferenceId)
        }
    }
}
