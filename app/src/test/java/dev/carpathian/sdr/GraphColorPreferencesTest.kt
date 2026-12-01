package dev.carpathian.sdr

import android.content.Context
import androidx.compose.ui.graphics.Color
import dev.carpathian.sdr.core.WaterfallPalette
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class GraphColorPreferencesTest {
    private fun prefs() =
        RuntimeEnvironment.getApplication()
            .getSharedPreferences("graph-colors-test", Context.MODE_PRIVATE)
            .also { it.edit().clear().commit() }

    @Test
    fun freshBlackDefaultsAndLegacyDefaultsAreIndependentOfFloorSettings() {
        val prefs = prefs()
        prefs.edit().putFloat("floor", -87f).putFloat("displayRange", 37f).commit()
        val colors = GraphColorPreferences(prefs)
        assertEquals(GraphColors(SpectrumTrace.CYAN, WaterfallPalette.ORIGINAL), colors.read(false))
        assertEquals(
            GraphColors(SpectrumTrace.AMBER, WaterfallPalette.COOL_BLUE),
            colors.read(true),
        )
        assertEquals(-87f, prefs.getFloat("floor", 0f), 0f)
        assertEquals(37f, prefs.getFloat("displayRange", 0f), 0f)
    }

    @Test
    fun selectionsPersistAcrossStoreRecreationAndThemeChanges() {
        val prefs = prefs()
        val colors = GraphColorPreferences(prefs)
        colors.setTrace(SpectrumTrace.WHITE)
        colors.setWaterfall(WaterfallPalette.GRAYSCALE)
        val restored = GraphColorPreferences(prefs)
        val expected = GraphColors(SpectrumTrace.WHITE, WaterfallPalette.GRAYSCALE)
        assertEquals(expected, restored.read(true))
        assertEquals(expected, restored.read(false))
        assertEquals(expected.signalColors, restored.read(true).signalColors)
        assertEquals(SpectrumTrace.WHITE.argb, restored.read(false).signalColors.spectrumArgb)
        assertEquals(
            WaterfallPalette.GRAYSCALE.argb(.5f),
            restored.read(false).signalColors.levelArgb(.5f),
        )
        colors.setTrace(SpectrumTrace.ORANGE)
        assertEquals(WaterfallPalette.GRAYSCALE, restored.read(true).waterfall)
        assertFalse(prefs.contains("blackThemeV1"))
    }

    @Test
    fun explicitColorsRoundTripInConfigurationBackup() {
        val values =
            mapOf<String, Any>(
                GraphColorPreferences.TRACE_KEY to SpectrumTrace.WHITE.id,
                GraphColorPreferences.WATERFALL_KEY to WaterfallPalette.GRAYSCALE.id,
            )
        val backup = ConfigurationBackup(emptyList(), emptyList(), emptyList(), values, true)
        assertEquals(values, BackupFormat.decode(BackupFormat.encode(backup)).radio)
    }

    @Test
    fun unknownIdsFallBackWithoutReplacingPreferences() {
        val prefs = prefs()
        prefs
            .edit()
            .putString(GraphColorPreferences.TRACE_KEY, "future-color")
            .putString(GraphColorPreferences.WATERFALL_KEY, "future-palette")
            .commit()
        val colors = GraphColorPreferences(prefs)
        assertEquals(
            GraphColors(SpectrumTrace.AMBER, WaterfallPalette.COOL_BLUE),
            colors.read(true),
        )
        assertEquals("future-color", prefs.getString(GraphColorPreferences.TRACE_KEY, null))
        prefs.edit().putBoolean(GraphColorPreferences.TRACE_KEY, true).commit()
        assertEquals(SpectrumTrace.AMBER, colors.read(true).trace)
    }

    @Test
    fun blackMaterialRolesAndChromeAreNeutralWithAlphaPreserved() {
        val scheme = receiverColorScheme(true)
        val roles =
            listOf(
                scheme.primary,
                scheme.onPrimary,
                scheme.secondary,
                scheme.tertiary,
                scheme.error,
                scheme.primaryContainer,
                scheme.secondaryContainer,
                scheme.tertiaryContainer,
                scheme.errorContainer,
                scheme.background,
                scheme.surface,
                scheme.surfaceVariant,
                scheme.surfaceTint,
                scheme.outline,
                scheme.inversePrimary,
                scheme.inverseSurface,
                scheme.inverseOnSurface,
                scheme.surfaceContainerLowest,
                scheme.surfaceContainerLow,
                scheme.surfaceContainer,
                scheme.surfaceContainerHigh,
                scheme.surfaceContainerHighest,
                scheme.surfaceDim,
                scheme.surfaceBright,
            )
        roles.forEach { c ->
            assertEquals(c.red, c.green, 0f)
            assertEquals(c.red, c.blue, 0f)
        }
        val neutral = monochromeArgb(0x124dd3e4)
        assertEquals(0x12, neutral ushr 24)
        assertEquals((neutral ushr 16) and 255, neutral and 255)
        assertEquals((neutral ushr 8) and 255, neutral and 255)
        assertNotEquals(Color.White, receiverColorScheme(false).primary)
    }
}
