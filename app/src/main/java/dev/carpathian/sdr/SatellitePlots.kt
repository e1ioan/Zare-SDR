package dev.carpathian.sdr

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import dev.carpathian.sdr.core.satellite.LookAngle
import dev.carpathian.sdr.core.satellite.Observer
import kotlin.math.*

@Composable
internal fun SatellitePlots(
    look: LookAngle,
    track: List<LookAngle>,
    trackLabel: String,
    observer: Observer?,
    sensorVisible: Boolean = true,
) {
    val preferences = LocalContext.current.getSharedPreferences("satellite-view", 0)
    var compass by rememberSaveable { mutableStateOf(preferences.getBoolean("compass", false)) }
    val heading = rememberSatelliteHeading(compass && sensorVisible, observer)
    val rotation = if (compass && heading.reliable) heading.degrees ?: 0.0 else 0.0
    val signals = selectedSignalColors()
    val color = Color(signals.spectrumArgb)
    val density = androidx.compose.ui.platform.LocalDensity.current.density
    val marker =
        remember(density, signals.markerArgb) { satelliteMapIcon(density, signals.markerArgb) }
    val grid = MaterialTheme.colorScheme.outline
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            "Sky track · $trackLabel",
            Modifier.weight(1f).padding(top = 16.dp),
            style = MaterialTheme.typography.bodySmall,
        )
        FilterChip(
            compass,
            {
                compass = !compass
                preferences.edit().putBoolean("compass", compass).apply()
            },
            enabled = heading.available,
            label = { Text(if (heading.available) "Compass" else "No compass") },
        )
    }
    if (compass && !heading.reliable)
        Text("Calibrate compass", style = MaterialTheme.typography.bodySmall)
    Canvas(Modifier.fillMaxWidth().height(220.dp)) {
        val r = min(size.width / 2, size.height / 2) - 22.dp.toPx()
        val center = Offset(size.width / 2, size.height / 2)
        fun point(azimuth: Double, distance: Float): Offset {
            val angle = Math.toRadians(azimuth - rotation)
            return center +
                Offset((sin(angle) * distance).toFloat(), (-cos(angle) * distance).toFloat())
        }
        for (fraction in listOf(1f, 2f / 3, 1f / 3)) drawCircle(
            grid,
            r * fraction,
            center,
            style = Stroke(1.dp.toPx()),
        )
        drawLine(grid, point(0.0, r), point(180.0, r))
        drawLine(grid, point(90.0, r), point(270.0, r))
        fun point(l: LookAngle) =
            point(l.azimuthDeg, ((1 - l.elevationDeg.coerceIn(0.0, 90.0) / 90) * r).toFloat())
        var prior: LookAngle? = null
        track.forEach { l ->
            if (l.elevationDeg >= 0 && prior?.elevationDeg?.let { it >= 0 } == true)
                drawLine(color, point(prior!!), point(l), 2.dp.toPx())
            prior = l
        }
        if (look.elevationDeg >= 0) {
            val centerPoint = point(look)
            val radius = 12.dp.toPx()
            drawContext.canvas.nativeCanvas.drawBitmap(
                marker,
                null,
                android.graphics.RectF(
                    centerPoint.x - radius,
                    centerPoint.y - radius,
                    centerPoint.x + radius,
                    centerPoint.y + radius,
                ),
                null,
            )
        }
        val paint =
            android.graphics.Paint().apply {
                this.color = grid.toArgb()
                textSize = 13.dp.toPx()
                textAlign = android.graphics.Paint.Align.CENTER
                isAntiAlias = true
            }
        listOf("N", "E", "S", "W").forEachIndexed { i, label ->
            val p = point(i * 90.0, r + 12.dp.toPx())
            drawContext.canvas.nativeCanvas.drawText(
                label,
                p.x,
                p.y - (paint.ascent() + paint.descent()) / 2,
                paint,
            )
        }
    }
}

@Composable
internal fun SatellitePassBadge(elevation: Double) {
    val quality = SatellitePassQuality.at(elevation)
    val colors = MaterialTheme.colorScheme
    val container =
        when (quality) {
            SatellitePassQuality.LOW -> colors.surfaceVariant
            SatellitePassQuality.FAIR -> colors.secondaryContainer
            SatellitePassQuality.GOOD -> colors.primaryContainer
            SatellitePassQuality.EXCELLENT -> colors.tertiaryContainer
        }
    val content =
        when (quality) {
            SatellitePassQuality.LOW -> colors.onSurfaceVariant
            SatellitePassQuality.FAIR -> colors.onSecondaryContainer
            SatellitePassQuality.GOOD -> colors.onPrimaryContainer
            SatellitePassQuality.EXCELLENT -> colors.onTertiaryContainer
        }
    Surface(color = container, contentColor = content, shape = MaterialTheme.shapes.small) {
        Text(
            quality.label,
            Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
            style = MaterialTheme.typography.labelSmall,
        )
    }
}
