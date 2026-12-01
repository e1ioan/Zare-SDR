package dev.carpathian.sdr.core

object RdsAvailability {
    fun accepts(frequencyHz: Long, mode: DemodMode) =
        mode == DemodMode.WFM && frequencyHz in 87_500_000L..108_000_000L
}
