package dev.carpathian.sdr

import android.content.SharedPreferences
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.edit
import kotlin.math.roundToInt

internal object DisplayPreferences {
    const val SPLIT_KEY = "spectrumFractionV1"
    const val FOCUS_CONTEXT_KEY = "focusContextSpectrumV1"
    const val SNAP_TO_SIGNAL_KEY = "flankSnapToSignalV1"
    const val DEFAULT_SPLIT = .34f

    /** Old profiles and backups without the switch used a linear display. */
    fun initializeFocusContext(prefs: SharedPreferences) {
        if (prefs.contains(FOCUS_CONTEXT_KEY)) return
        prefs.edit { putBoolean(FOCUS_CONTEXT_KEY, focusContext(prefs)) }
    }

    fun focusContext(prefs: SharedPreferences): Boolean =
        if (prefs.contains(FOCUS_CONTEXT_KEY))
            runCatching { prefs.getBoolean(FOCUS_CONTEXT_KEY, false) }.getOrDefault(false)
        else prefs.all.isEmpty()

    fun snapToSignal(prefs: SharedPreferences): Boolean =
        (prefs.all[SNAP_TO_SIGNAL_KEY] as? Boolean) ?: true

    fun spectrumFraction(prefs: SharedPreferences): Float =
        ((prefs.all[SPLIT_KEY] as? Float)?.takeIf { it.isFinite() } ?: DEFAULT_SPLIT).coerceIn(
            .25f,
            .75f,
        )
}

internal val LocalSpectrumFraction = staticCompositionLocalOf { DisplayPreferences.DEFAULT_SPLIT }
internal val LocalFocusContext = staticCompositionLocalOf { true }
internal val LocalSnapToSignal = staticCompositionLocalOf { true }

@Composable
internal fun DisplaySnapToSignal() {
    val prefs = LocalContext.current.getSharedPreferences("radio", 0)
    Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
        Switch(
            LocalSnapToSignal.current,
            onCheckedChange = { enabled ->
                prefs.edit { putBoolean(DisplayPreferences.SNAP_TO_SIGNAL_KEY, enabled) }
            },
        )
        Text("Snap to signal (compressed regions)", Modifier.padding(start = 8.dp))
    }
}

@Composable
internal fun DisplayFocusContext(onChange: (Boolean) -> Unit) {
    val prefs = LocalContext.current.getSharedPreferences("radio", 0)
    Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
        Switch(
            LocalFocusContext.current,
            onCheckedChange = { enabled ->
                prefs.edit { putBoolean(DisplayPreferences.FOCUS_CONTEXT_KEY, enabled) }
                onChange(enabled)
            },
        )
        Text("Keep full span visible when zoomed", Modifier.padding(start = 8.dp))
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun DisplayThemeSettings() {
    val prefs = LocalContext.current.getSharedPreferences("radio", 0)
    val black = LocalReceiverAppearance.current.black
    Text("Theme", style = MaterialTheme.typography.titleSmall)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        listOf(false to "Original", true to "Black").forEach { (value, label) ->
            FilterChip(
                selected = black == value,
                onClick = { prefs.edit { putBoolean("blackThemeV1", value) } },
                label = { Text(label) },
                modifier = Modifier.heightIn(min = 48.dp),
            )
        }
    }
    HorizontalDivider()
}

@Composable
internal fun DisplayPlotProportion() {
    val prefs = LocalContext.current.getSharedPreferences("radio", 0)
    val fraction = LocalSpectrumFraction.current
    val percent = (fraction * 100).roundToInt()
    Text("Spectrum $percent% · Waterfall ${100 - percent}%")
    ReceiverSlider(
        value = fraction,
        onChange = {
            prefs.edit { putFloat(DisplayPreferences.SPLIT_KEY, it.coerceIn(.25f, .75f)) }
        },
        modifier = Modifier.fillMaxWidth(),
        range = 0.25f..0.75f,
        label = "Spectrum share of plot area",
    )
}
