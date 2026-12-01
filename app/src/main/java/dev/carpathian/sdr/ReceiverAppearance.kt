package dev.carpathian.sdr

import android.content.SharedPreferences
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.edit

internal data class ReceiverAppearance(val black: Boolean = false, val battery: Boolean = true)

internal val LocalReceiverAppearance = staticCompositionLocalOf { ReceiverAppearance() }

@Composable
internal fun ReceiverAppTheme(content: @Composable () -> Unit) {
    val prefs = LocalContext.current.getSharedPreferences("radio", 0)
    fun read() =
        ReceiverAppearance(
            prefs.getBoolean("blackThemeV1", false),
            prefs.getBoolean("batteryIndicatorV1", true),
        )
    val graphPreferences = remember(prefs) { GraphColorPreferences(prefs) }
    var appearance by remember(prefs) { mutableStateOf(read()) }
    var spectrumFraction by
        remember(prefs) { mutableFloatStateOf(DisplayPreferences.spectrumFraction(prefs)) }
    var focusContext by remember(prefs) { mutableStateOf(DisplayPreferences.focusContext(prefs)) }
    var snapToSignal by remember(prefs) { mutableStateOf(DisplayPreferences.snapToSignal(prefs)) }
    var graphColors by remember(prefs) { mutableStateOf(graphPreferences.read(appearance.black)) }
    DisposableEffect(prefs) {
        val listener =
            SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
                if (key == null || key == DisplayPreferences.SPLIT_KEY)
                    spectrumFraction = DisplayPreferences.spectrumFraction(prefs)
                if (key == null || key == DisplayPreferences.FOCUS_CONTEXT_KEY)
                    focusContext = DisplayPreferences.focusContext(prefs)
                if (key == null || key == DisplayPreferences.SNAP_TO_SIGNAL_KEY)
                    snapToSignal = DisplayPreferences.snapToSignal(prefs)
                if (
                    key == null ||
                        key in setOf("blackThemeV1", "batteryIndicatorV1") ||
                        key in GraphColorPreferences.KEYS
                ) {
                    appearance = read()
                    graphColors = graphPreferences.read(appearance.black)
                }
            }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        appearance = read()
        spectrumFraction = DisplayPreferences.spectrumFraction(prefs)
        focusContext = DisplayPreferences.focusContext(prefs)
        snapToSignal = DisplayPreferences.snapToSignal(prefs)
        graphColors = graphPreferences.read(appearance.black)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    CompositionLocalProvider(
        LocalReceiverAppearance provides appearance,
        LocalGraphColors provides graphColors,
        LocalSpectrumFraction provides spectrumFraction,
        LocalFocusContext provides focusContext,
        LocalSnapToSignal provides snapToSignal,
    ) {
        MaterialTheme(colorScheme = receiverColorScheme(appearance.black), content = content)
    }
}

internal fun receiverColorScheme(black: Boolean): ColorScheme {
    val original =
        darkColorScheme(
            primary = Color(0xFF4DD3E4),
            background = Color(0xFF0F1720),
            surface = Color(0xFF202F3D),
            surfaceVariant = Color(0xFF49454F),
        )
    if (!black) return original
    val white = Color(0xFFEEEEEE)
    val grey = Color(0xFFB8B8B8)
    val surface = Color(0xFF111111)
    val raised = Color(0xFF202020)
    return original.copy(
        primary = white,
        onPrimary = Color.Black,
        primaryContainer = raised,
        onPrimaryContainer = white,
        inversePrimary = Color(0xFF444444),
        secondary = grey,
        onSecondary = Color.Black,
        secondaryContainer = raised,
        onSecondaryContainer = white,
        tertiary = white,
        onTertiary = Color.Black,
        tertiaryContainer = raised,
        onTertiaryContainer = white,
        background = Color.Black,
        onBackground = white,
        surface = surface,
        onSurface = white,
        surfaceVariant = raised,
        onSurfaceVariant = grey,
        surfaceTint = white,
        inverseSurface = white,
        inverseOnSurface = Color.Black,
        error = white,
        onError = Color.Black,
        errorContainer = Color(0xFF333333),
        onErrorContainer = white,
        outline = Color(0xFF888888),
        outlineVariant = Color(0xFF444444),
        scrim = Color.Black,
        surfaceContainerLowest = Color.Black,
        surfaceContainerLow = Color(0xFF0A0A0A),
        surfaceContainer = surface,
        surfaceContainerHigh = Color(0xFF1A1A1A),
        surfaceContainerHighest = Color(0xFF222222),
        surfaceDim = Color.Black,
        surfaceBright = Color(0xFF222222),
    )
}

@Composable
internal fun receiverChrome(original: Color): Color =
    if (LocalReceiverAppearance.current.black) Color(monochromeArgb(original.toArgb()))
    else original

@Composable
internal fun receiverSurface(original: Color, black: Color = Color(0xFF111111)): Color =
    if (LocalReceiverAppearance.current.black) black else original

@Composable
internal fun ReceiverAppearanceSettings(onDisplayColors: () -> Unit) {
    val prefs = LocalContext.current.getSharedPreferences("radio", 0)
    val appearance = LocalReceiverAppearance.current
    HorizontalDivider()
    Text("Appearance", style = MaterialTheme.typography.titleSmall)
    Row {
        Switch(appearance.black, { value -> prefs.edit { putBoolean("blackThemeV1", value) } })
        Text("Black theme", Modifier.align(androidx.compose.ui.Alignment.CenterVertically))
    }
    Row {
        Switch(
            appearance.battery,
            { value -> prefs.edit { putBoolean("batteryIndicatorV1", value) } },
        )
        Text(
            "Phone battery in header",
            Modifier.align(androidx.compose.ui.Alignment.CenterVertically),
        )
    }
    TextButton(onClick = onDisplayColors) { Text("Display colors") }
    Text(
        "Black theme uses neutral controls. Spectrum and waterfall colours are selected under Display → Colors.",
        style = MaterialTheme.typography.bodySmall,
    )
}
