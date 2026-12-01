package dev.carpathian.sdr.core

import kotlin.math.ln
import kotlin.math.pow

/**
 * White-noise approximation for Welch power (correlated windows use effective K). Wilson–Hilferty
 * gamma median/mean approximation; K=1 uses exact ln(2). This is a display estimate, not a
 * calibrated receiver/noise measurement.
 */
object SpectrumNoise {
    fun medianPowerRatio(effectiveAverages: Double): Double {
        require(effectiveAverages.isFinite() && effectiveAverages >= 1.0)
        return if (effectiveAverages == 1.0) ln(2.0)
        else (1.0 - 1.0 / (9.0 * effectiveAverages)).pow(3)
    }
}
