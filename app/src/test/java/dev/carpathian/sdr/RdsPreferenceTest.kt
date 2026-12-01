package dev.carpathian.sdr

import org.junit.Assert.*
import org.junit.Test

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [28], manifest = org.robolectric.annotation.Config.NONE)
class RdsPreferenceTest {
    @Test
    fun choiceSurvivesNewCoordinatorAndBothOnOffPersist() {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        context
            .getSharedPreferences("radio", android.content.Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        val first = RdsCoordinator()
        RdsPreference.restore(context, first)
        assertFalse(first.snapshot().enabled)
        RdsPreference.set(context, first, true)
        val restarted = RdsCoordinator()
        RdsPreference.restore(context, restarted)
        assertTrue(restarted.snapshot().enabled)
        RdsPreference.set(context, restarted, false)
        val again = RdsCoordinator()
        RdsPreference.restore(context, again)
        assertFalse(again.snapshot().enabled)
    }

    @Test
    fun restoreDoesNotOverrideAUserChoiceOrRestartAnExistingSession() {
        val c = RdsCoordinator()
        c.restorePreference(true)
        c.beginSource("live")
        val ticket = c.ticket()
        c.restorePreference(false)
        assertTrue(c.snapshot().enabled)
        assertEquals(ticket, c.ticket())
        c.setEnabled(true)
        assertEquals(ticket, c.ticket())
        c.setEnabled(false)
        c.restorePreference(true)
        assertFalse(c.snapshot().enabled)
        c.endSource("live")
    }
}
