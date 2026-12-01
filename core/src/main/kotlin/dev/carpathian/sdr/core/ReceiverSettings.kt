package dev.carpathian.sdr.core

enum class DemodMode(val nativeId: Int) {
    WFM(0),
    NFM(1),
    AM(2),
    USB(3),
    LSB(4),
}

/**
 * Immutable acquisition-time metadata; playback/decoders must not reinterpret queued blocks with
 * whatever mode the UI happens to show later.
 */
data class ReceiverSettings(
    val mode: DemodMode = DemodMode.WFM,
    val nfmBandwidthHz: Int = 12500,
    val squelchEnabled: Boolean = false,
    val squelchDbfs: Int = -50,
    val amBandwidthHz: Int = 10000,
    val amAgc: Boolean = true,
    val ssbBandwidthHz: Int = 2800,
) {
    init {
        require(nfmBandwidthHz in listOf(12500, 25000))
        require(ssbBandwidthHz in listOf(2400, 2800, 3200))
        require(amBandwidthHz in listOf(6000, 10000, 16000))
        require(squelchDbfs in -100..-20)
    }

    val bandwidthHz: Int
        get() =
            when (mode) {
                DemodMode.WFM -> 200000
                DemodMode.NFM -> nfmBandwidthHz
                DemodMode.AM -> amBandwidthHz
                else -> ssbBandwidthHz
            }

    val nativeBandwidth: Int
        get() =
            if (mode == DemodMode.AM) amBandwidthHz
            else if (mode == DemodMode.WFM || mode == DemodMode.NFM) nfmBandwidthHz
            else ssbBandwidthHz

    val nativeSquelch: Float
        get() = if (mode != DemodMode.WFM && squelchEnabled) squelchDbfs.toFloat() else -120f

    companion object {
        val DEFAULT = ReceiverSettings()
    }
}
