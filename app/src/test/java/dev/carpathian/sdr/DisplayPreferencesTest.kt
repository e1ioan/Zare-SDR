package dev.carpathian.sdr

import android.content.Context
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class DisplayPreferencesTest {
    @Test
    fun snapToSignalDefaultsOnForNewAndExistingProfilesAndPersistsOff() {
        val prefs = RuntimeEnvironment.getApplication().getSharedPreferences("signal-snap-test", 0)
        prefs.edit().clear().commit()
        assertTrue(DisplayPreferences.snapToSignal(prefs))
        prefs.edit().putBoolean("blackThemeV1", true).commit()
        assertTrue(DisplayPreferences.snapToSignal(prefs))
        val key = DisplayPreferences.SNAP_TO_SIGNAL_KEY
        prefs.edit().putBoolean(key, false).commit()
        assertFalse(DisplayPreferences.snapToSignal(prefs))
        prefs.edit().putString(key, "invalid").commit()
        assertTrue(DisplayPreferences.snapToSignal(prefs))
    }

    @Test
    fun fullSpanIsEnabledForNewProfilesAndRoundTripsWithSettings() {
        val prefs =
            RuntimeEnvironment.getApplication()
                .getSharedPreferences("focus-context-test", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        assertTrue(DisplayPreferences.focusContext(prefs))
        DisplayPreferences.initializeFocusContext(prefs)
        assertTrue(DisplayPreferences.focusContext(prefs))
        val key = DisplayPreferences.FOCUS_CONTEXT_KEY
        for (enabled in listOf(true, false)) {
            prefs.edit().putBoolean(key, enabled).commit()
            DisplayPreferences.initializeFocusContext(prefs)
            assertEquals(enabled, DisplayPreferences.focusContext(prefs))
            val b =
                ConfigurationBackup(
                    emptyList(),
                    emptyList(),
                    emptyList(),
                    mapOf(key to enabled),
                    true,
                )
            assertEquals(enabled, BackupFormat.decode(BackupFormat.encode(b)).radio[key])
        }
        val old = ConfigurationBackup(emptyList(), emptyList(), emptyList(), emptyMap(), true)
        val current = old.copy(radio = mapOf(key to true))
        assertFalse(
            RestoreSelection(setOf(RestorePart.SETTINGS)).apply(current, old).radio.containsKey(key)
        )
        assertEquals(
            true,
            RestoreSelection(setOf(RestorePart.BANDS)).apply(current, old).radio[key],
        )
        prefs.edit().putString(key, "not a boolean").commit()
        assertFalse(DisplayPreferences.focusContext(prefs))
    }

    @Test
    fun existingRadioProfileKeepsTheOldDefaultOnUpgrade() {
        val prefs = RuntimeEnvironment.getApplication().getSharedPreferences("display-upgrade", 0)
        prefs.edit().clear().putBoolean("blackThemeV1", true).commit()
        DisplayPreferences.initializeFocusContext(prefs)
        assertEquals(false, prefs.all[DisplayPreferences.FOCUS_CONTEXT_KEY])
        assertTrue(prefs.getBoolean("blackThemeV1", false))
    }

    @Test
    fun plotSplitSurvivesRecreationAndBoundsMalformedValues() {
        val prefs =
            RuntimeEnvironment.getApplication()
                .getSharedPreferences("display-test", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        assertEquals(.34f, DisplayPreferences.spectrumFraction(prefs), 0f)
        prefs.edit().putFloat(DisplayPreferences.SPLIT_KEY, .61f).commit()
        val reopened =
            RuntimeEnvironment.getApplication()
                .getSharedPreferences("display-test", Context.MODE_PRIVATE)
        assertEquals(.61f, DisplayPreferences.spectrumFraction(reopened), 0f)
        listOf(-1f to .25f, 2f to .75f, Float.NaN to .34f).forEach { (stored, expected) ->
            prefs.edit().putFloat(DisplayPreferences.SPLIT_KEY, stored).commit()
            assertEquals(expected, DisplayPreferences.spectrumFraction(prefs), 0f)
        }
        prefs.edit().putString(DisplayPreferences.SPLIT_KEY, "invalid").commit()
        assertEquals(.34f, DisplayPreferences.spectrumFraction(prefs), 0f)
    }

    @Test
    fun backupRoundTripsThemeColorsAndSplitAndRejectsInvalidProportion() {
        val values =
            mapOf<String, Any>(
                "blackThemeV1" to true,
                GraphColorPreferences.TRACE_KEY to SpectrumTrace.WHITE.id,
                DisplayPreferences.SPLIT_KEY to .75f,
            )
        val backup = ConfigurationBackup(emptyList(), emptyList(), emptyList(), values, true)
        assertEquals(values, BackupFormat.decode(BackupFormat.encode(backup)).radio)
        assertFalse(
            BackupFormat.decode(BackupFormat.encode(backup.copy(radio = emptyMap())))
                .radio
                .containsKey(DisplayPreferences.SPLIT_KEY)
        )
        try {
            BackupFormat.decode(
                BackupFormat.encode(backup.copy(radio = mapOf(DisplayPreferences.SPLIT_KEY to .9f)))
            )
            fail("Invalid split must not be restored")
        } catch (_: IllegalArgumentException) {}
    }
}
