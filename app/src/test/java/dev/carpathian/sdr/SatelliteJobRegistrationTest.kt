package dev.carpathian.sdr

import android.app.job.JobInfo
import android.app.job.JobScheduler
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowJobScheduler

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE, shadows = [RateLimitedJobs::class])
class SatelliteJobRegistrationTest {
    @Before
    @After
    fun isolateRepository() {
        SatelliteRepository::class.java.getDeclaredField("instance").apply {
            isAccessible = true
            set(null, null)
        }
        RateLimitedJobs.calls.set(0)
    }

    @Test
    fun repeatedJobCallbacksAndTabEntryDoNotReregisterPeriodicJobs() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val repository = SatelliteRepository.get(context)
        repository.load()
        repository.add(25544)
        repository.satelliteOptions(25544, null, listOf(30, 120))
        // Rebuilding from a periodic callback must not replace the running periodic job.
        // No observer is needed to exercise registration, without running orbital forecasts.
        repeat(300) { SatelliteReminders.reschedule(context) }
        assertEquals(
            "Two data changes plus one periodic registration",
            3,
            RateLimitedJobs.calls.get(),
        )
        val scheduler = context.getSystemService(JobScheduler::class.java)
        assertNotNull(
            scheduler.allPendingJobs.find { it.isPeriodic && it.intervalMillis == 3600000L }
        )

        repeat(300) { SatelliteUpdateJob.schedule(context, true) }
        assertEquals(
            "Opening the tab retains the existing orbital update job",
            4,
            RateLimitedJobs.calls.get(),
        )

        repository.satelliteOptions(25544, null, emptyList())
        SatelliteReminders.reschedule(context)
        assertFalse(
            scheduler.allPendingJobs.any {
                it.service.className.endsWith("SatelliteReminderJob") && it.isPeriodic
            }
        )
        repository.satelliteOptions(25544, null, listOf(30, 120))
        SatelliteReminders.reschedule(context)
        assertEquals(
            "Real changes still queue work and re-enable the periodic job",
            7,
            RateLimitedJobs.calls.get(),
        )
        assertEquals(listOf(30, 120), repository.state.value.entries.single().notificationMinutes)
        assertFalse(RadioService.radio.state.value.running)
    }
}

@Implements(className = "android.app.JobSchedulerImpl", isInAndroidSdk = false)
class RateLimitedJobs : ShadowJobScheduler.ShadowJobSchedulerImpl() {
    companion object {
        val calls = AtomicInteger()
    }

    @Implementation
    override fun schedule(job: JobInfo): Int {
        check(calls.incrementAndGet() <= 250) {
            "schedule()/enqueue() called more than 250 times in the past 60000ms"
        }
        return super.schedule(job)
    }
}
