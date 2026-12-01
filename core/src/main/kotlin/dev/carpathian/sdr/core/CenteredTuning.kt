package dev.carpathian.sdr.core

import kotlin.math.abs

object CenteredTuning {
    /** Minimum plot zoom for a centered view to fit within a fixed IQ capture. */
    fun fitZoom(zoom: Float, offset: Int, rate: Int): Float {
        val available = rate - 2.0 * abs(offset.toDouble())
        if (available <= 0.0) return 16f
        val minimum = rate / available
        val rounded = minimum.toFloat()
        val required = if (rounded.toDouble() < minimum) Math.nextUp(rounded) else rounded
        return maxOf(zoom, required).coerceIn(1f, 16f)
    }

    fun fits(offset: Long, rate: Int, zoom: Float): Boolean =
        abs(offset) <= rate / 2 - 125000 && abs(offset) + rate / (2.0 * zoom) <= rate / 2.0
}
