package dev.carpathian.sdr.core

/**
 * Visible coordinates relative to hardware IQ. Center follows the channel; zoom cannot expand
 * beyond the instantaneous capture bandwidth.
 */
data class FrequencyViewport(val zoom: Float = 1f, val center: Float = 0.5f) {
    init {
        require(zoom.isFinite() && zoom in 1f..16f && center.isFinite())
    }

    val left
        get() = center - 0.5f / zoom

    val right
        get() = center + 0.5f / zoom

    fun frequency(x: Float) = left + x.coerceIn(0f, 1f) / zoom

    fun screen(frequency: Float) = (frequency - left) * zoom
}
