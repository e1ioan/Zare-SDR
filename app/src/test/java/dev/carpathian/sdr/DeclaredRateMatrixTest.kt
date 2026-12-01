package dev.carpathian.sdr

import dev.carpathian.sdr.core.*
import dev.carpathian.sdr.core.decoders.acars.AviationPresets
import java.io.File
import org.junit.Assert.*
import org.junit.Test

class DeclaredRateMatrixTest {
    private val settings =
        mapOf(
            "RDS" to (100000000L to DemodMode.WFM),
            "ADSB" to (1090000000L to DemodMode.AM),
            "ACARS" to (131725000L to DemodMode.AM),
            "AIS" to (162000000L to DemodMode.NFM),
            "APRS" to (144800000L to DemodMode.NFM),
            "SSTV" to (145800000L to DemodMode.NFM),
            "RS41" to (403000000L to DemodMode.NFM),
            "ISM" to (433920000L to DemodMode.AM),
            "DMR" to (438500000L to DemodMode.NFM),
            "M17" to (433450000L to DemodMode.NFM),
            "YSF" to (433450000L to DemodMode.NFM),
            "DSTAR" to (433450000L to DemodMode.NFM),
            "BALLOON" to (434000000L to DemodMode.NFM),
        )

    @Test
    fun everyDeclaredSourceModeHasAnEligibilityResult() {
        val backends =
            listOf(
                RtlCapabilities.opened(RtlTcpSource.CAPABILITIES, 5, false, 29),
                RspSource.CAPABILITIES,
                RspSource.RSP1B_CAPABILITIES,
            )
        val supplied =
            javaClass
                .getResourceAsStream("/declared-rsp-modes.tsv")!!
                .bufferedReader()
                .use { it.readLines().drop(1) }
                .map { it.split('	') }
                .groupBy { it[0] }
                .map { (source, rows) ->
                    val range = 1000L..2000000000L
                    Capabilities(
                        source,
                        SampleFormat.CS16_LE,
                        rows.map { it[1].toInt() }.toSet(),
                        range,
                        modeOverrides =
                            rows.map {
                                QualifiedMode(
                                    it[1],
                                    range,
                                    it[1].toInt(),
                                    fixedControls =
                                        listOf(
                                            DeviceControl.Fixed(
                                                "source.adcResolution",
                                                "ADC resolution",
                                                it[3],
                                            )
                                        ),
                                    tunerFilterBandwidthHz = it[2].toInt(),
                                )
                            },
                    )
                }
        val sources = backends + supplied
        val rates = sources.flatMap { it.sampleRates }.distinct().sorted()
        assertEquals(decoderOrder.toSet(), settings.keys)
        val dir = File("build/reports/rate-matrix").apply { mkdirs() }
        val rows = mutableListOf("decoder\trate\tresult\tclock_or_reason")
        val modes = mutableListOf("declaration\tsource\tdecoder\trate\tusable_bandwidth\tresult")
        for ((id, pair) in settings) {
            for (rate in rates) {
                val (hz, demod) = pair
                val signal = DecoderSignal(hz, hz, rate, rate, demod)
                val result = DecoderEligibility.match(id, signal)
                val rejected =
                    when (id) {
                        "ADSB" -> rate < 2_000_000
                        "AIS",
                        "RS41",
                        "ISM",
                        "DMR" -> rate == 250_000
                        else -> false
                    }
                if (
                    rate in
                        setOf(
                            250000,
                            1024000,
                            1536000,
                            1800000,
                            2000000,
                            2048000,
                            2400000,
                            2560000,
                            3200000,
                            5120000,
                            6144000,
                            8192000,
                        )
                )
                    assertEquals("$id at $rate", !rejected, result.eligible)
                if (result.eligible) assertTrue(result.processingRate!! > 0)
                else assertFalse(result.reason.isNullOrBlank())
                rows +=
                    "$id\t$rate\t${if (result.eligible) "eligible" else "ineligible"}\t${result.processingRate ?: result.reason}"
                for ((index, caps) in sources.withIndex()) {
                    val mode = caps.modeFor(RadioConfig(hz, rate))
                    val valid =
                        mode?.let {
                            DecoderEligibility.match(
                                id,
                                signal.copy(bandwidth = it.usableBandwidthHz),
                            )
                        }
                    assertEquals(
                        valid?.eligible == true,
                        rate in DecoderEligibility.rates(id, caps, signal),
                    )
                    val contract =
                        if (index < backends.size) "build-219" else "parallel-RSP-declaration"
                    modes +=
                        "$contract\t${caps.name}\t$id\t$rate\t${mode?.usableBandwidthHz ?: 0}\t${valid?.reason ?: if (mode == null) "source has no mode" else "eligible"}"
                }
            }
        }
        val plans = mutableListOf("plan\trate\tresult\tclock_or_reason")
        for ((code, preset) in
            listOf(
                "eu" to AviationPresets.EUROPE_ACARS,
                "na" to AviationPresets.NORTH_AMERICA_ACARS,
            )) {
            val plan = preset.acarsPlan()
            for (rate in rates) {
                val s =
                    DecoderSignal(plan.centerHz, plan.channelsHz.first(), rate, rate, DemodMode.AM)
                val match = DecoderEligibility.match("ACARS", s, plan)
                plans +=
                    "$code\t$rate\t${if (match.eligible) "eligible" else "ineligible"}\t${match.reason ?: match.processingRate}"
            }
        }
        File(dir, "acars-plans.tsv").writeText(plans.joinToString("\n", postfix = "\n"))
        File(dir, "cells.tsv").writeText(rows.joinToString("\n", postfix = "\n"))
        File(dir, "source-modes.tsv").writeText(modes.joinToString("\n", postfix = "\n"))
    }

    @Test
    fun pickerResolutionComesFromTheModesReadOnlyControl() {
        val range = 1000L..2000000000L
        val modes =
            listOf(6144000 to "12-bit", 8192000 to "10-bit").map { (rate, value) ->
                QualifiedMode(
                    "adc-$rate",
                    range,
                    rate,
                    fixedControls =
                        listOf(DeviceControl.Fixed("source.adcResolution", "ADC resolution", value)),
                )
            }
        val caps =
            Capabilities(
                "Fixture",
                SampleFormat.CS16_LE,
                modes.map { it.sampleRate }.toSet(),
                range,
                modeOverrides = modes,
            )
        assertEquals(
            listOf("6.144 MS/s · 12-bit", "8.192 MS/s · 10-bit"),
            receiverRateChoices(caps, 403000000).map { it.label },
        )
        assertEquals("6.144 MS/s", modes[0].copy(fixedControls = emptyList()).rateLabel())
        assertEquals(
            "3.200 MS/s · 8-bit · may drop samples",
            RtlCapabilities.discovery("test").modeFor(RadioConfig(100000000, 3200000))!!.rateLabel(),
        )
    }

    @Test
    fun realFilterAndEveryChannelDetermineAdmission() {
        val base = DecoderSignal(1090000000, 1090000000, 5120000, 5000000, DemodMode.NFM)
        assertEquals(2048000, DecoderEligibility.match("ADSB", base).processingRate)
        assertFalse(DecoderEligibility.match("ADSB", base.copy(bandwidth = 1400000)).eligible)
        assertFalse(DecoderEligibility.match("ADSB", base.copy(center = 1080000000)).eligible)
        val plan = AviationPresets.NORTH_AMERICA_ACARS.acarsPlan()
        val bank =
            base.copy(
                center = plan.centerHz,
                listening = plan.channelsHz.first(),
                mode = DemodMode.AM,
            )
        assertFalse(
            DecoderEligibility.match("ACARS", bank.copy(bandwidth = 1536000), plan).eligible
        )
        assertTrue(DecoderEligibility.match("ACARS", bank, plan).eligible)
        val caps = RtlCapabilities.opened(RtlTcpSource.CAPABILITIES, 5, false, 0)
        assertEquals(2048000, DecoderEligibility.nearest("ADSB", caps, base.copy(rate = 1800000)))
        assertEquals("may drop samples", caps.modeFor(RadioConfig(100000000, 3200000))?.rateWarning)
    }
}

/** Independent rate-picker expectations for the declared backend rates. */
internal fun expectedRspRates(
    caps: Capabilities,
    center: Long,
    wideField: Boolean = false,
): List<Int> {
    if (caps.modeFor(RadioConfig(center, 2_000_000))?.adcResolution() != null) {
        return listOf(2_000_000, 2_048_000, 5_120_000, 6_144_000, 8_192_000)
    }
    return if (wideField || center in 118_000_000L..137_000_000L) listOf(2_000_000, 5_120_000)
    else listOf(2_000_000)
}
