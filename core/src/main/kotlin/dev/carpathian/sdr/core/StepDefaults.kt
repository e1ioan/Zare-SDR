package dev.carpathian.sdr.core

object StepDefaults {
    fun forReceiver(frequencyHz: Long, mode: DemodMode): Long =
        KnownBands.shortcuts
            .filter { frequencyHz in it.band.low..it.band.high && it.receiver.mode == mode }
            .minByOrNull { it.band.high - it.band.low }
            ?.stepHz
            ?: when (mode) {
                DemodMode.WFM -> 100000L
                DemodMode.NFM -> 12500L
                DemodMode.AM -> 1000L
                DemodMode.USB,
                DemodMode.LSB -> 100L
            }
}
