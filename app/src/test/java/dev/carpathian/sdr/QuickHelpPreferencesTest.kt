package dev.carpathian.sdr

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class QuickHelpPreferencesTest {
    @Test
    fun dismissalSurvivesNewInstanceAndRadioSettingsReset() {
        val app = RuntimeEnvironment.getApplication()
        val prefs = app.getSharedPreferences("onboarding", 0)
        prefs.edit().clear().commit()
        assertTrue(QuickHelpPreferences(prefs).shouldShow())
        QuickHelpPreferences(prefs).dismiss()
        app.getSharedPreferences("radio", 0).edit().clear().commit()
        assertFalse(QuickHelpPreferences(app.getSharedPreferences("onboarding", 0)).shouldShow())
    }
}
