package dev.carpathian.sdr.core

/** RTL2832 transport modes. Both USB and RTL0 use the driver tuner enumeration. */
object RtlCapabilities {
    val rates =
        setOf(250_000, 1_024_000, 1_536_000, 1_800_000, 2_048_000, 2_400_000, 2_560_000, 3_200_000)
    private val discoveryBand = 500_000L..2_200_000_000L
    private val rafael = listOf(24_000_000L..1_766_000_000L)
    private val tunerBands =
        mapOf(
            1 to listOf(52_000_000L..1_099_999_999L, 1_250_000_001L..2_200_000_000L),
            2 to listOf(22_000_000L..948_600_000L),
            3 to listOf(22_000_000L..1_100_000_000L),
            4 to listOf(146_000_000L..308_000_000L, 438_000_000L..924_000_000L),
            5 to rafael,
            6 to rafael,
        )

    private fun modes(bands: List<LongRange>) =
        rates.flatMap { rate ->
            bands.mapIndexed { i, band ->
                QualifiedMode(
                    "rtl-$rate-$i",
                    band,
                    rate,
                    fixedControls =
                        listOf(
                            DeviceControl.Fixed(ADC_RESOLUTION_CONTROL, "IQ resolution", "8-bit")
                        ),
                    tunerFilterBandwidthHz = rate,
                    rateWarning = if (rate == 3_200_000) "may drop samples" else null,
                )
            }
        }

    fun discovery(name: String) =
        Capabilities(
            name,
            sampleRates = rates,
            frequencyRangeHz = discoveryBand,
            canRetune = true,
            gain = GainCapabilities.Indexed(),
            gainControlId = "rtl.gain",
            modeOverrides = modes(listOf(discoveryBand)),
        )

    fun opened(base: Capabilities, tuner: Int, blogV4: Boolean, gains: Int): Capabilities {
        val bands =
            if (tuner == 6 && blogV4) listOf(500_000L..1_766_000_000L)
            else tunerBands[tuner] ?: rafael
        return base.copy(
            frequencyRangeHz = bands.first().first..bands.last().last,
            modeOverrides = modes(bands),
            gain = GainCapabilities.Indexed(gains),
        )
    }
}
