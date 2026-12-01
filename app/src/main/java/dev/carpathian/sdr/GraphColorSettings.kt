package dev.carpathian.sdr

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import dev.carpathian.sdr.core.WaterfallPalette

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun GraphColorSettings() {
    val prefs = LocalContext.current.getSharedPreferences("radio", 0)
    val store = remember(prefs) { GraphColorPreferences(prefs) }
    val colors = LocalGraphColors.current
    Text("Spectrum trace", style = MaterialTheme.typography.titleSmall)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        SpectrumTrace.entries.forEach { trace ->
            FilterChip(
                selected = colors.trace == trace,
                onClick = { store.setTrace(trace) },
                label = { Text(trace.label) },
                leadingIcon = {
                    Canvas(Modifier.size(18.dp)) {
                        drawLine(
                            Color(trace.argb),
                            Offset(0f, center.y),
                            Offset(size.width, center.y),
                            3.dp.toPx(),
                        )
                    }
                },
                modifier =
                    Modifier.heightIn(min = 48.dp).semantics {
                        contentDescription = "Spectrum trace ${trace.label}"
                    },
            )
        }
    }
    Text("Waterfall palette", style = MaterialTheme.typography.titleSmall)
    WaterfallPalette.entries.forEach { palette ->
        Surface(
            onClick = { store.setWaterfall(palette) },
            color =
                if (colors.waterfall == palette) MaterialTheme.colorScheme.surfaceVariant
                else Color.Transparent,
            modifier =
                Modifier.fillMaxWidth().heightIn(min = 56.dp).semantics(mergeDescendants = true) {
                    contentDescription = "Waterfall palette ${palette.label}"
                    selected = colors.waterfall == palette
                },
        ) {
            Row(
                Modifier.fillMaxWidth().padding(8.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
            ) {
                Text(
                    (if (colors.waterfall == palette) "✓ " else "") + palette.label,
                    Modifier.weight(1f),
                )
                Canvas(Modifier.width(128.dp).height(20.dp)) {
                    for (i in 0 until 128) {
                        val value = i / 127f
                        val argb = palette.argb(value)
                        drawRect(
                            Color(argb),
                            Offset(size.width * i / 128, 0f),
                            Size(size.width / 128 + 1, size.height),
                        )
                    }
                }
            }
        }
    }
    Text(
        "Colours apply immediately and are saved. Adjust floor and range in Levels.",
        style = MaterialTheme.typography.bodySmall,
    )
}
