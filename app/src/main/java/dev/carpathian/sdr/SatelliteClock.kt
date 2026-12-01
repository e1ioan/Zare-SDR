package dev.carpathian.sdr

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import dev.carpathian.sdr.core.satellite.SatellitePass
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.math.abs

internal data class SatelliteClockPhase(val label: String, val level: Float?)

/** Pass progress, not received RF strength. Incomplete horizon bounds stay explicitly unknown. */
internal fun satelliteClockPhase(now: Instant, pass: SatellitePass?): SatelliteClockPhase {
    if (pass == null) return SatelliteClockPhase("No pass", null)
    if (pass.continuouslyVisible) return SatelliteClockPhase("Visible", null)
    val rise = pass.horizonRise
    val set = pass.horizonSet
    val peak = pass.maximum.time
    if (rise != null && now < rise) return SatelliteClockPhase("Upcoming", 0f)
    if (set != null && now >= set) return SatelliteClockPhase("Departed", 0f)
    if (rise == null || set == null || peak <= rise || peak >= set)
        return SatelliteClockPhase("Visible", null)
    val level =
        if (now <= peak)
            Duration.between(rise, now).toMillis().toFloat() /
                Duration.between(rise, peak).toMillis()
        else
            Duration.between(now, set).toMillis().toFloat() / Duration.between(peak, set).toMillis()
    return SatelliteClockPhase(
        when {
            abs(Duration.between(peak, now).seconds) <= 5 -> "At peak"
            now < peak -> "Approaching"
            else -> "Departing"
        },
        level.coerceIn(0f, 1f),
    )
}

internal fun satelliteClockText(now: Instant, zone: ZoneId = ZoneId.systemDefault()): String =
    DateTimeFormatter.ofPattern("HH:mm:ss").withZone(zone).format(now)

@Composable
internal fun SatelliteClock(now: Instant, pass: SatellitePass?, name: String?) {
    val phase = satelliteClockPhase(now, pass)
    val colors = selectedSignalColors()
    val background =
        phase.level?.let { Color(colors.levelArgb(it)) } ?: MaterialTheme.colorScheme.surfaceVariant
    val foreground = if (background.luminance() > .179f) Color.Black else Color.White
    val zone = ZoneId.systemDefault()
    val text = satelliteClockText(now, zone)
    Surface(
        color = background,
        contentColor = foreground,
        shape = MaterialTheme.shapes.small,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
        modifier =
            Modifier.semantics {
                contentDescription =
                    "$text $zone · ${name ?: "No satellite"} · ${phase.label}; pass progress"
            },
    ) {
        Column(Modifier.padding(horizontal = 8.dp, vertical = 3.dp)) {
            Text(
                text,
                fontFamily = FontFamily.Monospace,
                style = MaterialTheme.typography.titleMedium,
            )
            Text(phase.label, style = MaterialTheme.typography.labelSmall)
        }
    }
}
