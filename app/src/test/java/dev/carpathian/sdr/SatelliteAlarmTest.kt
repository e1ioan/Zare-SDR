package dev.carpathian.sdr

import android.Manifest
import android.app.*
import android.app.job.JobScheduler
import android.content.*
import com.google.gson.Gson
import dev.carpathian.sdr.core.satellite.*
import java.time.Instant
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlarmManager

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE)
class SatelliteAlarmTest {
    @Test
    fun permissionFallbackExactUpgradeDeliveryDeepLinkDuplicatesStalePlanAndReboot() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val repository = SatelliteRepository.get(context)
        repository.load()
        val epoch = Instant.now().toString().removeSuffix("Z")
        repository.importText(
            """[{"NORAD_CAT_ID":25544,"OBJECT_NAME":"ISS fixture","EPOCH":"$epoch","MEAN_MOTION":15.5,"ECCENTRICITY":0.001,"INCLINATION":51.6,"RA_OF_ASC_NODE":12.3,"ARG_OF_PERICENTER":40.0,"MEAN_ANOMALY":30.0,"BSTAR":0.0001}]"""
        )
        repository.observer(Observer(41.1579, -8.6291, 100.0), 0.0, 24)
        repository.satelliteOptions(25544, null, listOf(30, 60, 120, 1440))
        ShadowAlarmManager.setCanScheduleExactAlarms(false)
        shadowOf(context).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        SatelliteReminders.reschedule(context)
        val manager = context.getSystemService(AlarmManager::class.java)
        assertTrue(shadowOf(manager).scheduledAlarms.isEmpty())
        assertTrue(SatelliteReminders.status.value.contains("blocked"))
        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        SatelliteReminders.reschedule(context)
        val inexact = shadowOf(manager).scheduledAlarms
        assertTrue(inexact.isNotEmpty())
        assertTrue(
            inexact.all {
                it.windowLengthMs != ShadowAlarmManager.WINDOW_EXACT && it.isAllowWhileIdle
            }
        )
        assertTrue(SatelliteReminders.status.value.contains("may be late"))
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
        SatelliteReminders.reschedule(context)
        val exact = shadowOf(manager).scheduledAlarms
        assertTrue(exact.isNotEmpty())
        assertFalse(SatelliteReminders.status.value.contains("exact alarms", ignoreCase = true))
        assertTrue(exact.all { it.windowLengthMs == ShadowAlarmManager.WINDOW_EXACT })
        val prefs = context.getSharedPreferences("satellite-alarms-v1", 0)
        val alarms = Gson().fromJson(prefs.getString("alarms", null), Array<PassAlarm>::class.java)
        val first = alarms.first()
        val intent =
            shadowOf(
                    exact
                        .first {
                            shadowOf(it.operation).savedIntent.getStringExtra("key") == first.key
                        }
                        .operation
                )
                .savedIntent
        val notices = context.getSystemService(NotificationManager::class.java)
        SatelliteReminders.deliver(context, intent, Instant.parse(first.triggerUtc))
        assertEquals(1, shadowOf(notices).allNotifications.size)
        val notification = shadowOf(notices).allNotifications.single()
        assertEquals("ISS fixture", notification.extras.getString(Notification.EXTRA_TITLE))
        assertTrue(notification.extras.getString(Notification.EXTRA_TEXT)!!.contains("SSTV"))
        val open = shadowOf(notification.contentIntent).savedIntent
        assertEquals("Satellites", open.getStringExtra(PlaybackNotice.DESTINATION))
        SatelliteNavigation.accept(open)
        val openingSerial = SatelliteNavigation.request.value!!.serial
        SatelliteNavigation.accept(Intent(open))
        assertEquals(openingSerial, SatelliteNavigation.request.value!!.serial)
        assertEquals(first.catalogNumber, SatelliteNavigation.request.value!!.catalog)
        assertEquals(first.aosUtc, SatelliteNavigation.request.value!!.aos)
        assertFalse(RadioService.radio.state.value.running)
        SatelliteReminders.deliver(context, intent, Instant.parse(first.triggerUtc))
        assertEquals(1, shadowOf(notices).allNotifications.size)
        val invalid = Intent(intent).putExtra("generation", "obsolete")
        SatelliteReminders.deliver(context, invalid, Instant.parse(first.triggerUtc))
        assertEquals(1, shadowOf(notices).allNotifications.size)
        // Preference changes invalidate a plan even before the queued job runs.
        repository.satelliteOptions(25544, null, emptyList())
        val next = alarms.first { it.key != first.key }
        val nextIntent =
            shadowOf(
                    exact
                        .first {
                            shadowOf(it.operation).savedIntent.getStringExtra("key") == next.key
                        }
                        .operation
                )
                .savedIntent
        SatelliteReminders.deliver(context, nextIntent, Instant.parse(next.triggerUtc))
        assertEquals(1, shadowOf(notices).allNotifications.size)
        SatelliteReminders.reschedule(context)
        assertTrue(shadowOf(manager).scheduledAlarms.isEmpty())
        repository.satelliteOptions(25544, null, listOf(30, 120))
        SatelliteReminders.reschedule(context)
        val pending = shadowOf(manager).scheduledAlarms.first()
        val removedIntent = Intent(shadowOf(pending.operation).savedIntent)
        val removedAlarm =
            Gson().fromJson(prefs.getString("alarms", null), Array<PassAlarm>::class.java).single {
                it.key == removedIntent.getStringExtra("key")
            }
        repository.remove(25544)
        SatelliteReminders.deliver(context, removedIntent, Instant.parse(removedAlarm.triggerUtc))
        assertEquals(1, shadowOf(notices).allNotifications.size)
        SatelliteReminders.reschedule(context)
        assertTrue(shadowOf(manager).scheduledAlarms.isEmpty())
        SatelliteRescheduleReceiver().onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED))
        assertTrue(
            context.getSystemService(JobScheduler::class.java).allPendingJobs.any {
                it.service.className.endsWith("SatelliteReminderJob")
            }
        )
    }
}
