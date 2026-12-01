package dev.carpathian.sdr

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp

internal const val FAVORITES_SCAN_PANEL = "Scan favorites"

/** Radar sweep shortcut. Its dot and accessible state distinguish an active scan in both themes. */
@Composable
internal fun FavoriteScanShortcut(active: Boolean, onClick: () -> Unit) {
    val color =
        if (active) MaterialTheme.colorScheme.primary
        else MaterialTheme.colorScheme.onSurfaceVariant
    IconButton(
        onClick = onClick,
        modifier =
            Modifier.size(40.dp).semantics {
                contentDescription = "Open favorites scan controls"
                stateDescription = if (active) "Scanning" else "Scan off"
            },
    ) {
        Canvas(Modifier.size(24.dp)) {
            val radius = size.minDimension * .38f
            val stroke = Stroke(1.5.dp.toPx())
            drawCircle(color, radius, center, style = stroke)
            drawCircle(color, radius * .5f, center, style = stroke)
            drawLine(color, center, center + Offset(radius * .7f, -radius * .7f), stroke.width)
            drawCircle(color, 1.5.dp.toPx(), center)
            if (active)
                drawCircle(
                    color,
                    2.5.dp.toPx(),
                    Offset(size.width - 2.5.dp.toPx(), size.height - 2.5.dp.toPx()),
                )
        }
    }
}
