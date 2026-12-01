package dev.carpathian.sdr.core

/**
 * Navigation entries for the existing receive guides. Entries are reference tuning points, not
 * station availability, a complete channel plan or a transmit permission.
 */
data class BandShortcut(
    val band: FrequencyBand,
    val entryHz: Long,
    val receiver: ReceiverSettings,
    val stepHz: Long,
    val id: String = band.low.toString(),
) {
    init {
        require(entryHz in band.low..band.high)
        RadioConfig(entryHz)
        require(stepHz > 0)
    }
}

object KnownBands {
    const val MAX_LOCAL_BANDS = 100
    const val MAX_BANDS = 256

    val defaults =
        SpectrumGuide.bands.map { band ->
            when (band.low) {
                87500000L -> BandShortcut(band, 100000000, ReceiverSettings(DemodMode.WFM), 100000)
                117975000L -> BandShortcut(band, 125000000, ReceiverSettings(DemodMode.AM), 25000)
                144000000L -> BandShortcut(band, 145500000, ReceiverSettings(DemodMode.NFM), 12500)
                156025000L ->
                    BandShortcut(
                        band,
                        156800000,
                        ReceiverSettings(DemodMode.NFM, nfmBandwidthHz = 25000),
                        25000,
                    )
                160625000L ->
                    BandShortcut(
                        band,
                        160650000,
                        ReceiverSettings(DemodMode.NFM, nfmBandwidthHz = 25000),
                        25000,
                    )
                430000000L -> BandShortcut(band, 433500000, ReceiverSettings(DemodMode.NFM), 12500)
                446000000L -> BandShortcut(band, 446006250, ReceiverSettings(DemodMode.NFM), 12500)
                else -> error("Band needs an explicit receive shortcut: ${band.label}")
            }
        }
    @Volatile
    var shortcuts: List<BandShortcut> = defaults
        private set

    fun configure(values: List<BandShortcut>) {
        validate(values)
        shortcuts = values.toList()
    }

    fun validate(values: List<BandShortcut>) {
        require(values.size <= MAX_BANDS) { "Maximum $MAX_BANDS bands" }
        require(values.map { it.id }.distinct().size == values.size) { "Duplicate band" }
        values.forEach {
            require(it.id.isNotBlank() && it.id.length <= 80)
            require(it.band.label.isNotBlank() && it.band.label.length <= 64) {
                "Name: 1–64 characters"
            }
            require(
                it.band.low in FrequencyInput.RADIO_RANGE_HZ &&
                    it.band.high in FrequencyInput.RADIO_RANGE_HZ &&
                    it.band.low < it.band.high
            ) {
                "Band must be within the radio frequency range"
            }
            require(it.stepHz in 1..1000000) { "Step: 1–1000000 Hz" }
        }
    }

    fun match(
        bands: List<BandShortcut>,
        hz: Long,
        mode: DemodMode,
        preferredId: String? = null,
    ): BandShortcut? =
        bands
            .asSequence()
            .filter { hz in it.band.low..it.band.high }
            .minWithOrNull(
                compareBy<BandShortcut> { it.id != preferredId }
                    .thenBy { it.band.high - it.band.low }
                    .thenBy { it.receiver.mode != mode }
            )

    fun stepLabel(hz: Long): String =
        if (hz < 1000) "$hz Hz"
        else if (hz % 1000 == 0L) "${hz/1000} kHz"
        else "${java.math.BigDecimal.valueOf(hz,3).stripTrailingZeros().toPlainString()} kHz"
}
