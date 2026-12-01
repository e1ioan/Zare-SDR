package dev.carpathian.sdr

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import dev.carpathian.sdr.core.SignalColors
import dev.carpathian.sdr.core.signalid.*
import java.util.Locale
import kotlin.math.*

@Composable
internal fun SpectrogramPlot(
    s: BurstSpectrogram?,
    range: SignalTimeRange,
    mode: SpectrogramView?,
    maximized: Boolean,
    title: String = "Selected burst spectrogram",
    status: String? = null,
) {
    val palette = selectedSignalColors()
    val background = MaterialTheme.colorScheme.surfaceVariant
    Text("$title · " + (mode?.label() ?: "Audio"), style = MaterialTheme.typography.labelLarge)
    Box(
        Modifier.fillMaxWidth()
            .height(if (maximized) 200.dp else 112.dp)
            .testTag("spectrogram-chart")
    ) {
        Canvas(Modifier.matchParentSize()) {
            if (s == null) drawRect(background)
            else drawMeasuredSpectrum(s, range, palette, background)
        }
        if (status != null) {
            Surface(
                modifier = Modifier.align(if (s == null) Alignment.Center else Alignment.TopEnd),
                shape = MaterialTheme.shapes.small,
                color = MaterialTheme.colorScheme.surface,
            ) {
                Text(
                    status,
                    Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                    style = MaterialTheme.typography.labelSmall,
                )
            }
        }
    }
    val legend =
        s?.let {
            val sparse =
                (1 until s.centersMs.size).any {
                    s.centersMs[it] - s.centersMs[it - 1] > s.windowMs
                }
            (if (mode == SpectrogramView.RF) "RF offset " else "Audio frequency ") +
                (if (mode == SpectrogramView.RF) "%+.2f to %+.2f kHz" else "%.2f to %.2f kHz")
                    .plus(" · %.2f ms FFT · −60…0 dB%s")
                    .format(
                        Locale.US,
                        s.firstHz / 1000,
                        (s.firstHz + (s.bins - 1) * s.stepHz) / 1000,
                        s.windowMs,
                        if (sparse) " · sparse time windows" else "",
                    )
        }
    Text(legend.orEmpty(), style = MaterialTheme.typography.labelSmall)
    if (mode == SpectrogramView.FM_AUDIO) {
        Text("FM discriminator · no de-emphasis", style = MaterialTheme.typography.labelSmall)
    }
    Text(
        "%.2f – %.2f ms".format(Locale.US, range.startMs, range.endMs),
        style = MaterialTheme.typography.labelSmall,
    )
}

internal fun DrawScope.drawMeasuredSpectrum(
    s: BurstSpectrogram,
    range: SignalTimeRange,
    palette: SignalColors,
    background: Color,
) {
    drawRect(background)
    val span = range.widthMs.coerceAtLeast(1.0 / 64)
    val dx = size.width / span
    val binHeight = size.height / s.bins
    // For long selections the windows may be sparse. Leave the unmeasured times blank.
    for (row in s.centersMs.indices) {
        val center = s.centersMs[row]
        // Overlapping FFTs share the display at their midpoint. Each cell is centred on
        // its own measurement and never extends outside its actual time support.
        val lower = if (row == 0) range.startMs else (s.centersMs[row - 1] + center) * .5
        val upper =
            if (row == s.centersMs.lastIndex) range.endMs else (s.centersMs[row + 1] + center) * .5
        val leftMs = maxOf(range.startMs, lower, center - s.windowMs * .5)
        val rightMs = minOf(range.endMs, upper, center + s.windowMs * .5)
        val left = ((leftMs - range.startMs) * dx).toFloat()
        val right = ((rightMs - range.startMs) * dx).toFloat()
        for (bin in 0 until s.bins) {
            val level = s.relativeDb[row * s.bins + bin]
            if (!level.isFinite()) continue
            val fraction = ((level + 60) / 60).coerceIn(0f, 1f)
            drawRect(
                Color(palette.levelArgb(fraction)),
                Offset(left, size.height - (bin + 1) * binHeight),
                Size((right - left).coerceAtLeast(.1f), binHeight),
            )
        }
    }
}
