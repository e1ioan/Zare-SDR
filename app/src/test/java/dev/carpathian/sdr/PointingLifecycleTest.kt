package dev.carpathian.sdr

import android.app.Activity
import android.content.pm.ActivityInfo
import android.os.SystemClock
import android.os.Vibrator
import android.view.WindowManager
import androidx.lifecycle.*
import dev.carpathian.sdr.core.satellite.pointing.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class PointingLifecycleTest {
    private class Backend : SatelliteOrientationBackend {
        override val available = true
        var starts = 0
        var stops = 0
        var receiver: ((SatelliteOrientation) -> Unit)? = null

        override fun start(deliver: (SatelliteOrientation) -> Unit): Boolean {
            starts++
            receiver = deliver
            return true
        }

        override fun stop() {
            stops++
        }
    }

    private class Owner : LifecycleOwner {
        val registry = LifecycleRegistry(this)
        override val lifecycle: Lifecycle
            get() = registry
    }

    @Test
    fun sharedRegistrationVisibilityResumeAndLateCallbacks() {
        val b = Backend()
        val source = SatelliteOrientationOwner(b)
        val owner = Owner()
        owner.registry.currentState = Lifecycle.State.STARTED
        val sky = SatelliteOrientationLease(source, owner.lifecycle, true)
        val point = SatelliteOrientationLease(source, owner.lifecycle, true)
        val hidden = SatelliteOrientationLease(source, owner.lifecycle, false)
        assertEquals(0, b.starts)
        owner.registry.currentState = Lifecycle.State.RESUMED
        assertEquals(1, b.starts)
        sky.close()
        assertEquals(0, b.stops)
        val old = b.receiver!!
        owner.registry.currentState = Lifecycle.State.STARTED
        assertEquals(1, b.stops)
        assertNull(source.state.value.pose)
        owner.registry.currentState = Lifecycle.State.RESUMED
        assertEquals(2, b.starts)
        old(
            SatelliteOrientation(
                true,
                PointingPose(Rotation(listOf(1.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0)), 1, 3),
            )
        )
        assertNull(source.state.value.pose)
        point.close()
        hidden.close()
        assertEquals(2, b.stops)
        source.close()
        assertEquals(2, b.stops)
    }

    @Test
    fun missingSensorStaysUnavailable() {
        val source =
            SatelliteOrientationOwner(
                object : SatelliteOrientationBackend {
                    override val available = false

                    override fun start(deliver: (SatelliteOrientation) -> Unit): Boolean =
                        error("must not register")

                    override fun stop() = Unit
                }
            )
        source.acquire(Any())
        assertFalse(source.state.value.available)
        source.close()
    }

    @Test
    fun orientationPolicyKeepAwakeAndHapticsAreScoped() {
        val c = Robolectric.buildActivity(Activity::class.java).setup()
        val a = c.get()
        a.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        val lease = PointingWindowLease(a, a.window)
        lease.activate()
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_LOCKED, a.requestedOrientation)
        assertTrue(
            a.window.attributes.flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON != 0
        )
        lease.close()
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE, a.requestedOrientation)
        assertEquals(
            0,
            a.window.attributes.flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
        )
        a.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        lease.activate()
        lease.close()
        assertTrue(
            a.window.attributes.flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON != 0
        )
        val context = RuntimeEnvironment.getApplication()
        val vibrator = context.getSystemService(Vibrator::class.java)
        shadowOf(vibrator).setHasVibrator(true)
        val h = AndroidPointingHaptics(context)
        h.pulse(false)
        assertTrue(shadowOf(vibrator).isVibrating)
        h.cancel("guidance state")
        assertFalse(shadowOf(vibrator).isVibrating)
        h.pulse(true)
        h.cancel("guidance state")
        assertFalse(shadowOf(vibrator).isVibrating)
        c.pause().stop().destroy()
    }

    @Test
    fun timedSaveSurvivesInScreenCancelsUntilDisposal() =
        kotlinx.coroutines.runBlocking {
            val context = RuntimeEnvironment.getApplication()
            val vibrator = context.getSystemService(Vibrator::class.java)
            shadowOf(vibrator).setHasVibrator(true)
            val h = AndroidPointingHaptics(context)
            savePointingCalibration(0, { true }, h::calibrationComplete) {}
            assertFalse(shadowOf(vibrator).isVibrating)
            savePointingCalibration(3, { true }, h::calibrationComplete) {}
            h.cancel("guidance state")
            SystemClock.sleep(435)
            h.cancel("window lease cleanup")
            val log = RadioService.radio.exportLog()
            assertTrue(log.contains("PointingHaptics completion cue requested durationMs=460"))
            assertTrue(
                log.contains(
                    "PointingHaptics vibrate cue=completion hasVibrator=true result=submitted"
                )
            )
            assertTrue(
                log.contains("PointingHaptics cancel caller=window lease cleanup suppressed=true")
            )
            assertTrue(shadowOf(vibrator).isVibrating)
            assertArrayEquals(
                longArrayOf(0, 25, 80, 25, 200, 25, 80, 25),
                shadowOf(vibrator).pattern,
            )
            h.cancel("guidance effect finally")
            assertTrue(shadowOf(vibrator).isVibrating)
            h.pulse(false)
            assertArrayEquals(
                longArrayOf(0, 25, 80, 25, 200, 25, 80, 25),
                shadowOf(vibrator).pattern,
            )
            h.pulse(true)
            assertArrayEquals(
                longArrayOf(0, 25, 80, 25, 200, 25, 80, 25),
                shadowOf(vibrator).pattern,
            )
            // Only actual screen disposal may interrupt the completion.
            h.dispose()
            assertFalse(shadowOf(vibrator).isVibrating)
            h.calibrationComplete()
            SystemClock.sleep(461)
            h.pulse(false)
            assertEquals(20L, shadowOf(vibrator).milliseconds)
            h.cancel("guidance effect finally")
            assertFalse(shadowOf(vibrator).isVibrating)
        }
}
