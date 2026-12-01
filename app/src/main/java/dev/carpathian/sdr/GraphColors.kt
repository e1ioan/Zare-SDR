package dev.carpathian.sdr

import android.content.SharedPreferences
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.core.content.edit
import dev.carpathian.sdr.core.SignalColors
import dev.carpathian.sdr.core.WaterfallPalette

enum class SpectrumTrace(val id: String, val label: String, val argb: Int) {
    WHITE("white", "White", 0xffeeeeee.toInt()),
    AMBER("amber", "Amber", 0xffe7b35b.toInt()),
    CYAN("cyan", "Cyan", 0xff4dd3e4.toInt()),
    GREEN("green", "Green", 0xff68dc88.toInt()),
    ORANGE("orange", "Orange", 0xffff8b38.toInt());

    companion object {
        fun fromId(id: String?): SpectrumTrace? = entries.firstOrNull { it.id == id }
    }
}

/** Immutable selected graph colors. Safe to pass to presentation consumers. */
data class GraphColors(val trace: SpectrumTrace, val waterfall: WaterfallPalette) {
    val signalColors: SignalColors = SignalColors(trace.argb, waterfall)
}

/** Reacts to preference/theme changes without exposing preference keys to consumers. */
@Composable
@ReadOnlyComposable
fun selectedSignalColors(): SignalColors = LocalGraphColors.current.signalColors

val LocalGraphColors = staticCompositionLocalOf {
    GraphColors(SpectrumTrace.CYAN, WaterfallPalette.ORIGINAL)
}

/** Explicit graph choices are independent of the app theme and of floor/range controls. */
class GraphColorPreferences(private val prefs: SharedPreferences) {
    private fun savedId(key: String): String? =
        runCatching { prefs.getString(key, null) }.getOrNull()

    fun read(black: Boolean) =
        GraphColors(
            SpectrumTrace.fromId(savedId(TRACE_KEY))
                ?: if (black) SpectrumTrace.AMBER else SpectrumTrace.CYAN,
            WaterfallPalette.fromId(savedId(WATERFALL_KEY))
                ?: if (black) WaterfallPalette.COOL_BLUE else WaterfallPalette.ORIGINAL,
        )

    fun setTrace(value: SpectrumTrace) {
        prefs.edit { putString(TRACE_KEY, value.id) }
    }

    fun setWaterfall(value: WaterfallPalette) {
        prefs.edit { putString(WATERFALL_KEY, value.id) }
    }

    companion object {
        const val TRACE_KEY = "spectrumTraceColorV1"
        const val WATERFALL_KEY = "waterfallPaletteV1"
        val KEYS = setOf(TRACE_KEY, WATERFALL_KEY)
    }
}

/** Preserve alpha while mapping UI decoration to neutral grey. Graph data bypass this. */
internal fun monochromeArgb(argb: Int): Int {
    val grey =
        (((argb ushr 16) and 255) * 54 + ((argb ushr 8) and 255) * 183 + (argb and 255) * 19) / 256
    return (argb and 0xff000000.toInt()) or (grey shl 16) or (grey shl 8) or grey
}
