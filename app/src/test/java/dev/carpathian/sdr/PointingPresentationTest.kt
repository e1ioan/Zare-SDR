package dev.carpathian.sdr

import android.app.Dialog
import android.content.pm.ActivityInfo
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import dev.carpathian.sdr.core.satellite.Observer
import dev.carpathian.sdr.core.satellite.SatelliteEntry
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowDialog

class PointingTestActivity : ComponentActivity()

@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class PointingPresentationTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test
    fun lowAccuracyWarningDoesNotMaskFreshGuidanceAndStaleRemainsVisible() {
        val activity = Robolectric.buildActivity(PointingTestActivity::class.java).setup()
        var accuracy by mutableStateOf(0)
        var now by mutableStateOf(1_100_000_000L)
        activity.get().setContent {
            MaterialTheme {
                PointingSensorLabel(
                    SatelliteOrientation(
                        true,
                        dev.carpathian.sdr.core.satellite.pointing.PointingPose(
                            dev.carpathian.sdr.core.satellite.pointing.Rotation(
                                listOf(1.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0)
                            ),
                            1_000_000_000L,
                            accuracy,
                        ),
                    ),
                    now,
                )
            }
        }
        compose.onNodeWithText("Low compass accuracy", substring = true).assertExists()
        compose.runOnIdle { accuracy = 1 }
        compose.onNodeWithText("Low compass accuracy", substring = true).assertExists()
        compose.runOnIdle { accuracy = 2 }
        compose.onNodeWithText("Compass quality: medium").assertExists()
        compose.runOnIdle { now = 1_600_000_000L }
        compose.onNodeWithText("Orientation stale").assertExists()
        activity.pause().stop().destroy()
    }

    @Test
    fun sharedActionFromPassDetailsAndLiveBackRestoresViewAndOrientation() {
        val context = RuntimeEnvironment.getApplication()
        val repository = SatelliteRepository(context, storageName = "point-ui-${UUID.randomUUID()}")
        runBlocking { repository.load() }
        var starts = 0
        var stops = 0
        val sensor =
            SatelliteOrientationOwner(
                object : SatelliteOrientationBackend {
                    override val available = true

                    override fun start(deliver: (SatelliteOrientation) -> Unit): Boolean {
                        starts++
                        return true
                    }

                    override fun stop() {
                        stops++
                    }
                }
            )
        val activity = Robolectric.buildActivity(PointingTestActivity::class.java).setup()
        val a = activity.get()
        a.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR
        var previous by mutableStateOf("Pass details")
        var opened by mutableStateOf(false)
        a.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalSatelliteOrientation provides sensor) {
                    Column {
                        Text(previous)
                        PointAntennaAction { opened = true }
                    }
                    if (opened)
                        AntennaPointingScreen(
                            SatelliteEntry(25544, "Fixture satellite"),
                            SatelliteData(observer = Observer(41.0, -8.0)),
                            null,
                            repository,
                        ) {
                            opened = false
                        }
                }
            }
        }
        assertEquals(androidx.lifecycle.Lifecycle.State.RESUMED, a.lifecycle.currentState)
        val before = RadioService.radio.state.value
        val tracking = RadioService.satellites.state.value
        for (parent in listOf("Pass details", "Live")) {
            compose.runOnIdle { previous = parent }
            compose.onNodeWithText("Point antenna").performClick()
            compose.onNodeWithTag("antenna-pointing").assertExists()
            compose.runOnIdle {
                ShadowDialog.getShownDialogs().last().window!!.decorView.let { root ->
                    org.robolectric.shadow.api.Shadow.extract<
                            org.robolectric.shadows.ShadowViewRootImpl
                        >(
                            org.robolectric.util.ReflectionHelpers.callInstanceMethod<Any>(
                                root,
                                "getViewRootImpl",
                            )
                        )
                        .callWindowFocusChanged(true)
                }
            }
            compose.waitForIdle()
            compose.runOnIdle {
                assertEquals(ActivityInfo.SCREEN_ORIENTATION_LOCKED, a.requestedOrientation)
            }
            compose.runOnIdle { ShadowDialog.getShownDialogs().last().onBackPressed() }
            compose.onNodeWithTag("antenna-pointing").assertDoesNotExist()
            compose.onNodeWithText(parent).assertExists()
            compose.runOnIdle {
                assertEquals(ActivityInfo.SCREEN_ORIENTATION_SENSOR, a.requestedOrientation)
            }
        }
        assertEquals(2, starts)
        assertEquals(2, stops)
        assertEquals(before, RadioService.radio.state.value)
        assertEquals(tracking, RadioService.satellites.state.value)
        sensor.close()
        activity.pause().stop().destroy()
    }
}
