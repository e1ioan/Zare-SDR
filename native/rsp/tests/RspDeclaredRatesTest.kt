// SPDX-License-Identifier: GPL-3.0-or-later
package dev.carpathian.sdr

import dev.carpathian.sdr.core.RadioConfig
import dev.carpathian.sdr.core.SampleFormat
import dev.carpathian.sdr.rsp.NativeRsp
import org.junit.Assert.*
import org.junit.Test

/** Host-only test. The validation build of libzare_rsp_probe links the USB emulator. */
class RspDeclaredRatesTest {
    private val filters =
        mapOf(
            2_000_000 to 1_536_000,
            2_048_000 to 1_536_000,
            5_120_000 to 5_000_000,
            6_144_000 to 6_000_000,
            8_192_000 to 7_000_000,
        )
    private val bits =
        mapOf(2_000_000 to 14, 2_048_000 to 12, 5_120_000 to 14, 6_144_000 to 12, 8_192_000 to 10)
    private val centers = listOf(100_000_000L, 433_000_000L, 1_090_000_000L)

    @Test
    fun everyPickerAndStartupSeeTheSameModesInEveryBuild() {
        for ((isB, middle) in listOf(false to 60_000_000L, true to 50_000_000L)) {
            val caps = if (isB) RspSource.RSP1B_CAPABILITIES else RspSource.CAPABILITIES
            for (field in listOf(false, true)) {
                assertSame(caps, RspSource.capabilitiesFor(isB, field))
            }
            assertEquals(SampleFormat.CS16_LE, caps.sampleFormat)
            assertEquals(filters.keys, caps.sampleRates)
            for ((rate, filter) in filters) {
                val modes = caps.qualifiedModes.filter { it.sampleRate == rate }
                assertEquals(
                    listOf(
                        1_000L until middle,
                        middle until 1_000_000_000L,
                        1_000_000_000L..2_000_000_000L,
                    ),
                    modes.map { it.frequencyRangeHz },
                )
                for ((mode, maxLna) in modes.zip(listOf(6, 9, 8))) {
                    assertEquals(filter, mode.tunerFilterBandwidthHz)
                    assertEquals(
                        "${bits.getValue(rate)}-bit",
                        mode.fixedControls.single { it.id == RspSource.ADC_RESOLUTION }.value,
                    )
                    assertEquals(
                        0..maxLna,
                        mode.integerControls.single { it.id == RspSource.LNA_CONTROL }.values,
                    )
                    assertEquals(
                        "Off",
                        mode.fixedControls.single { it.id == RspSource.BIAS_T_CONTROL }.value,
                    )
                    for (hz in listOf(mode.frequencyRangeHz.first, mode.frequencyRangeHz.last)) {
                        assertSame(mode, caps.modeFor(RadioConfig(hz, rate)))
                    }
                }
            }
            for (hz in centers + listOf(1_000L, 117_999_999L, 137_000_001L, 2_000_000_000L)) {
                assertEquals(filters.keys.toList(), caps.sampleRatesAt(hz))
                val choices = receiverRateChoices(caps, hz)
                assertEquals(filters.keys.toList(), choices.map { it.rate })
                assertTrue(choices.all { it.available })
                for (rate in filters.keys) {
                    val request = RadioConfig(hz, rate)
                    assertSame(request, receiverStartConfig(caps, request))
                }
            }
            for (hz in listOf(999L, 2_000_000_001L)) assertTrue(caps.sampleRatesAt(hz).isEmpty())
            for (rate in listOf(62_500, 1_024_000, 2_400_000, 10_000_000)) {
                assertNull(caps.modeFor(RadioConfig(100_000_000, rate)))
            }
        }
    }

    @Test
    fun aMissingMismatchedOrMalformedFirmwareCatalogueCannotPublishReady() {
        fun metadata(vararg catalogue: Long) = LongArray(34) + catalogue
        for (bad in
            listOf(
                LongArray(34),
                metadata(2, 1, 2_000_000, 1_536_000, 14),
                metadata(1, 2, 2_000_000, 1_536_000, 14),
                metadata(1, 1, 2_000_000, 0, 14),
                metadata(1, 1, 2_000_000, 1_536_000, 0),
                metadata(1, 2, 2_000_000, 1_536_000, 14, 2_000_000, 1_536_000, 14),
            )) {
            assertThrows(IllegalStateException::class.java) { RspSource.openedCapabilities(1, bad) }
        }
        val oneMode = RspSource.openedCapabilities(1, metadata(1, 1, 5_120_000, 5_000_000, 14))
        assertEquals(listOf(5_120_000), oneMode.sampleRatesAt(433_000_000))
        assertEquals(listOf(5_120_000), receiverRateChoices(oneMode, 433_000_000L).map { it.rate })
    }

    @Test
    fun startEachDeclaredModeAndCompareNativeMetadataWithThePicker() {
        val (profile, caps) =
            when (System.getenv("ZARE_RSP_MOCK_MODEL")) {
                "RSP1A" -> 1 to RspSource.CAPABILITIES
                "RSP1B" -> 2 to RspSource.RSP1B_CAPABILITIES
                else ->
                    error("Select the host USB emulator with ZARE_RSP_MOCK_MODEL=RSP1A or RSP1B")
            }
        val block = ByteArray(4 * caps.maxComplexSamplesPerBlock)
        val meta = LongArray(RspSource.catalogMetadataSize)
        for (hz in centers + listOf(caps.frequencyRangeHz.first, caps.frequencyRangeHz.last)) {
            for (rate in caps.sampleRatesAt(hz)) {
                val initial = RadioConfig(hz, rate)
                val handle = NativeRsp.create()
                try {
                    NativeRsp.openWithAutoIf(handle, 0, profile, rate, hz, 3, 50, false)
                    val bytes = NativeRsp.read(handle, block, meta)
                    assertTrue(bytes in 4..block.size)
                    assertEquals(meta[1] * 4, bytes.toLong())
                    val opened = RspSource.openedCapabilities(profile, meta)
                    assertEquals(caps.qualifiedModes, opened.qualifiedModes)
                    assertEquals(receiverRateChoices(caps, hz), receiverRateChoices(opened, hz))
                    RspSource.checkProgrammedMode(initial, opened, meta)
                    assertTrue(meta[2] and 1L != 0L)
                    val end = meta[0] + meta[1]
                    val next =
                        initial.copy(
                            frequencyHz =
                                if (hz == caps.frequencyRangeHz.last) hz - 100_000L
                                else hz + 100_000L
                        )
                    NativeRsp.configureWithAutoIf(handle, rate, next.frequencyHz, 4, 45, false)
                    assertTrue(NativeRsp.read(handle, block, meta) > 0)
                    RspSource.checkProgrammedMode(next, caps, meta)
                    assertTrue(meta[0] >= end)
                    assertEquals(20L, meta[2] and 20L) // Reconfigured | UnknownGap
                } finally {
                    NativeRsp.close(handle, meta)
                }
            }
        }
    }
}
