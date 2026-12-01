package dev.carpathian.sdr

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.carpathian.sdr.core.satellite.pointing.CalibrationReference

/** Scrollable alignment instructions with a large, thumb-reachable calibration action. */
@Composable
internal fun PointingAlignmentPage(
    referenceName: String,
    referenceId: String?,
    reference: CalibrationReference?,
    sensor: SatelliteOrientation,
    nowNanos: Long,
    pitch: Boolean,
    onPitch: (Boolean) -> Unit,
    delaySeconds: Int,
    onDelay: (Int) -> Unit,
    busy: Boolean,
    saving: Boolean,
    countdown: Int?,
    canMeasure: Boolean,
    onMeasure: () -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val instructions: @Composable () -> Unit = {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text("Align with $referenceName", style = MaterialTheme.typography.titleLarge)
            reference?.let {
                Text(
                    "True azimuth %.1f°%s"
                        .format(
                            it.azimuth,
                            it.elevation?.let { e -> " · elevation %.1f°".format(e) }
                                ?: " · elevation unknown",
                        )
                )
            }
            if (referenceId == "Sun")
                Text(
                    "Use a shadow/alignment method. Never look directly at the Sun.",
                    color = MaterialTheme.colorScheme.error,
                )
            if (reference?.elevation?.let { it < 15 } == true)
                Text("Low-horizon refraction/obstructions increase uncertainty.")
            Text(
                "Top edge forward, screen up. Tap Calibrate, use the countdown to aim, then hold steady during measurement (up to 3 seconds)."
            )
            if (referenceId != "landmark")
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(pitch, onPitch, enabled = !busy)
                    Text("Also calibrate mounting pitch (roll within 10°)", Modifier.weight(1f))
                }
            PointingSensorLabel(sensor, nowNanos)
            if (reference?.elevation?.let { it !in 10.0..75.0 } == true)
                Text("Choose a reference between 10° and 75° elevation.")
            Text(
                "Heading only by default. One observation cannot correct arbitrary magnetic interference.",
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
    BoxWithConstraints(modifier.fillMaxSize().testTag("pointing-alignment-page")) {
        val landscape = maxWidth >= 560.dp && maxWidth > maxHeight
        val controls: @Composable () -> Unit = {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Start delay", style = MaterialTheme.typography.labelLarge)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (seconds in listOf(0, 3, 5)) {
                        val label = if (seconds == 0) "Now" else "$seconds s"
                        FilterChip(
                            selected = delaySeconds == seconds,
                            onClick = { onDelay(seconds) },
                            label = { Text(label) },
                            enabled = !busy,
                            modifier =
                                Modifier.weight(1f)
                                    .heightIn(min = 48.dp)
                                    .testTag("pointing-delay-$seconds"),
                        )
                    }
                }
                if (countdown != null)
                    Text(
                        "$countdown",
                        Modifier.fillMaxWidth().testTag("pointing-calibration-countdown"),
                        textAlign = TextAlign.Center,
                        style = MaterialTheme.typography.headlineLarge,
                    )
                Text(
                    when {
                        saving -> "Saving calibration…"
                        countdown != null -> "Keep aiming. Measurement starts automatically."
                        busy -> "Measuring · hold steady…"
                        else -> "Aim at $referenceName before measurement starts."
                    },
                    style = MaterialTheme.typography.bodyMedium,
                )
                Button(
                    onClick = { if (busy) onCancel() else onMeasure() },
                    enabled = !saving && (busy || canMeasure),
                    modifier =
                        Modifier.fillMaxWidth()
                            .heightIn(min = if (landscape) 88.dp else 112.dp)
                            .testTag("pointing-measure"),
                    contentPadding = PaddingValues(16.dp),
                ) {
                    Text(
                        when {
                            saving -> "Saving…"
                            countdown != null -> "Cancel countdown"
                            busy -> "Cancel measurement"
                            delaySeconds == 0 -> "Measure and save"
                            else -> "Calibrate in $delaySeconds seconds"
                        },
                        style = MaterialTheme.typography.titleLarge,
                        textAlign = TextAlign.Center,
                    )
                }
            }
        }
        if (landscape)
            Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                Box(Modifier.weight(1f).fillMaxHeight()) { instructions() }
                Box(
                    Modifier.weight(1f).fillMaxHeight(),
                    contentAlignment = Alignment.BottomCenter,
                ) {
                    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
                        controls()
                    }
                }
            }
        else
            Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Box(Modifier.weight(1f).fillMaxWidth()) { instructions() }
                controls()
            }
    }
}
