package dev.carpathian.sdr

import android.Manifest
import android.app.AlarmManager
import android.app.PendingIntent
import dev.carpathian.sdr.core.satellite.Observer
import java.time.Instant
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowAlarmManager

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE, shadows = [RejectingAlarms::class])
class SatelliteReminderFailureTest {
    // Robolectric replaces the Application/files directory between test classes while reusing
    // the sandbox. Do not retain a repository bound to another test's Application.
    @Before
    @After
    fun isolateRepository() {
        SatelliteRepository::class.java.getDeclaredField("instance").apply {
            isAccessible = true
            set(null, null)
        }
    }

    @Test
    fun savedThirtyMinuteAndTwoHourAlertsSurviveRepeatedRegistrationFailureAndRecovery() =
        runBlocking {
            val context = RuntimeEnvironment.getApplication()
            val repository = SatelliteRepository.get(context)
            repository.load()
            val epoch = Instant.now().toString().removeSuffix("Z")
            repository.importText(
                """[{"NORAD_CAT_ID":25544,"OBJECT_NAME":"ISS fixture","EPOCH":"$epoch","MEAN_MOTION":15.5,"ECCENTRICITY":0.001,"INCLINATION":51.6,"RA_OF_ASC_NODE":12.3,"ARG_OF_PERICENTER":40.0,"MEAN_ANOMALY":30.0,"BSTAR":0.0001}]"""
            )
            repository.observer(Observer(41.1579, -8.6291, 100.0), 0.0, 24)
            repository.satelliteOptions(25544, null, listOf(30, 120))
            shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
            ShadowAlarmManager.setCanScheduleExactAlarms(false)
            RejectingAlarms.reject = true
            repeat(2) {
                SatelliteReminders.reschedule(context)
                assertTrue(
                    SatelliteReminders.status.value.contains("Simulated registration failure")
                )
                assertTrue(SatelliteReminders.lastFailure.value!!.contains("IllegalStateException"))
            }
            val restored = SatelliteRepository(context)
            restored.load()
            assertTrue(restored.state.value.status, restored.state.value.entries.isNotEmpty())
            assertEquals(listOf(30, 120), restored.state.value.entries.single().notificationMinutes)
            assertNotNull(restored.state.value.entries.single().orbit)
            assertFalse(RadioService.radio.state.value.running)
            RejectingAlarms.reject = false
            // Bad cached delivery metadata must not make every later tab entry fail.
            context
                .getSharedPreferences("satellite-alarms-v1", 0)
                .edit()
                .putString("delivered", """[{"losUtc":"invalid"}]""")
                .commit()
            SatelliteReminders.reschedule(context)
            assertTrue(SatelliteReminders.status.value.contains("upcoming alerts"))
            assertTrue(
                shadowOf(context.getSystemService(AlarmManager::class.java))
                    .scheduledAlarms
                    .isNotEmpty()
            )
        }
}

@Implements(AlarmManager::class)
class RejectingAlarms : ShadowAlarmManager() {
    companion object {
        var reject = true
    }

    @Implementation
    override fun setAndAllowWhileIdle(type: Int, triggerAtMillis: Long, operation: PendingIntent) {
        if (reject) throw IllegalStateException("Simulated registration failure")
        super.setAndAllowWhileIdle(type, triggerAtMillis, operation)
    }
}
