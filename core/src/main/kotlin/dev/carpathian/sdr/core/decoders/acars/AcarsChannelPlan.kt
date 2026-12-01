package dev.carpathian.sdr.core.decoders.acars

import dev.carpathian.sdr.core.ProcessingRates
import java.util.Collections
import kotlin.math.abs

/**
 * Immutable channel set; preferred rate/center are profile suggestions, never sample relabelling.
 */
class AcarsChannelPlan(
    val id: String,
    channels: List<Long>,
    val centerHz: Long,
    val preferredRate: Int,
) {
    val channelsHz: List<Long> = Collections.unmodifiableList(channels.toList())

    init {
        require(id.isNotBlank() && id.length <= 80)
        require(channelsHz.size in 1..8 && channelsHz.distinct().size == channelsHz.size)
        require(channelsHz.all { it in 118_000_000L..137_000_000L })
        require(accepts(preferredRate, centerHz)) { "Channels need DC and captured-band margins" }
    }

    fun accepts(rate: Int, center: Long): Boolean =
        ProcessingRates.acars(rate) && fits(rate, center)

    /** A bank keeps the captured span until its channel branches translate. */
    fun acceptsPool(rate: Int, center: Long): Boolean = accepts(rate, center)

    private fun fits(rate: Int, center: Long): Boolean =
        center in 117_000_000L..138_000_000L &&
            channelsHz.all { abs(it - center) in DC_MARGIN_HZ..(rate / 2L - EDGE_MARGIN_HZ) }

    companion object {
        const val DC_MARGIN_HZ = 20_000L
        const val EDGE_MARGIN_HZ = 32_000L
    }
}

enum class AviationLink {
    ACARS,
    VDL2,
}

/** VDL2 entries are planning metadata only. They cannot construct an ACARS decoder. */
class AviationPreset(
    val id: String,
    val label: String,
    val link: AviationLink,
    channels: List<Long>,
    val centerHz: Long,
    val sampleRate: Int,
) {
    val channelsHz: List<Long> = Collections.unmodifiableList(channels.toList())

    init {
        AcarsChannelPlan(id, channelsHz, centerHz, sampleRate)
    }

    fun acarsPlan(): AcarsChannelPlan {
        require(link == AviationLink.ACARS) { "VDL2 needs its separate D8PSK/AVLC decoder" }
        return AcarsChannelPlan(id, channelsHz, centerHz, sampleRate)
    }
}

object AviationPresets {
    // Retain the acquisition suggestions used by stored presets and fixture exporters.
    // A decoder selection keeps the operator's active rate.
    private val defaultRate = dev.carpathian.sdr.core.DEFAULT_IQ_SAMPLE_RATE

    val EUROPE_ACARS =
        AviationPreset(
            "eu-acars",
            "Europe ACARS",
            AviationLink.ACARS,
            listOf(131_725_000, 131_525_000, 131_825_000, 131_850_000),
            131_625_000,
            defaultRate,
        )
    val NORTH_AMERICA_ACARS =
        AviationPreset(
            "na-acars-main",
            "USA / Canada ACARS main",
            AviationLink.ACARS,
            listOf(131_550_000, 130_025_000, 130_450_000, 131_125_000, 131_725_000),
            130_875_000,
            2 * defaultRate,
        )
    val NORTH_AMERICA_LOW =
        AviationPreset(
            "na-acars-129",
            "USA / Canada ACARS 129.125 (optional)",
            AviationLink.ACARS,
            listOf(129_125_000),
            129_200_000,
            defaultRate,
        )
    val NORTH_AMERICA_HIGH =
        AviationPreset(
            "na-acars-136",
            "USA / Canada ACARS 136.850",
            AviationLink.ACARS,
            listOf(136_850_000),
            136_925_000,
            defaultRate,
        )
    val JAPAN_ACARS =
        AviationPreset(
            "jp-acars",
            "Japan ACARS",
            AviationLink.ACARS,
            listOf(131_450_000),
            131_525_000,
            defaultRate,
        )
    val WORLD_ACARS =
        AviationPreset(
            "world-acars",
            "Worldwide ACARS fallback",
            AviationLink.ACARS,
            listOf(131_550_000),
            131_625_000,
            defaultRate,
        )
    val EUROPE_VDL2 =
        AviationPreset(
            "eu-vdl2",
            "Europe VDL2 (planned)",
            AviationLink.VDL2,
            listOf(136_975_000, 136_725_000, 136_775_000, 136_825_000, 136_875_000),
            136_850_000,
            defaultRate,
        )
    val NORTH_AMERICA_VDL2 =
        AviationPreset(
            "na-vdl2",
            "USA / Canada VDL2 (planned)",
            AviationLink.VDL2,
            listOf(136_975_000, 136_650_000, 136_700_000, 136_800_000),
            136_825_000,
            defaultRate,
        )
    val JAPAN_VDL2 =
        AviationPreset(
            "jp-vdl2",
            "Japan VDL2 (planned)",
            AviationLink.VDL2,
            listOf(136_975_000),
            136_900_000,
            defaultRate,
        )
    val WORLD_VDL2 =
        AviationPreset(
            "world-vdl2",
            "Worldwide VDL2 fallback (planned)",
            AviationLink.VDL2,
            listOf(136_975_000),
            136_900_000,
            defaultRate,
        )
    val acars: List<AviationPreset> =
        Collections.unmodifiableList(
            listOf(
                EUROPE_ACARS,
                NORTH_AMERICA_ACARS,
                NORTH_AMERICA_LOW,
                NORTH_AMERICA_HIGH,
                JAPAN_ACARS,
                WORLD_ACARS,
            )
        )
    val plannedVdl2: List<AviationPreset> =
        Collections.unmodifiableList(
            listOf(EUROPE_VDL2, NORTH_AMERICA_VDL2, JAPAN_VDL2, WORLD_VDL2)
        )
}
