package dev.carpathian.sdr

import java.math.BigDecimal
import java.util.Locale

/** Elevation describes geometry only, not transmitter activity or reception quality. */
internal enum class SatellitePassQuality(val label: String) {
    LOW("Low"),
    FAIR("Fair"),
    GOOD("Good"),
    EXCELLENT("Excellent");

    companion object {
        fun at(elevation: Double) =
            when {
                elevation >= 45.0 -> EXCELLENT
                elevation >= 30.0 -> GOOD
                elevation >= 20.0 -> FAIR
                else -> LOW
            }
    }
}

internal fun satelliteFrequency(hz: Long) = String.format(Locale.getDefault(), "%.6f MHz", hz / 1e6)

internal fun satelliteOffset(hz: Long) = String.format(Locale.getDefault(), "%+.3f kHz", hz / 1e3)

internal fun satelliteUnitInput(hz: Long, places: Int) =
    BigDecimal.valueOf(hz, places).stripTrailingZeros().toPlainString()

internal fun satelliteParseUnit(text: String, places: Int): Long? =
    runCatching {
            text.trim().replace(',', '.').toBigDecimal().movePointRight(places).longValueExact()
        }
        .getOrNull()

/** Circular low pass avoids a full rotation at north. */
internal class SatelliteHeadingFilter {
    private var previous: Double? = null

    fun update(degrees: Double): Double {
        val next = previous?.let { it + ((degrees - it + 540) % 360 - 180) * 0.2 } ?: degrees
        return ((next % 360 + 360) % 360).also { previous = it }
    }
}
