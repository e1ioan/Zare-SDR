package dev.carpathian.sdr

import android.content.pm.ActivityInfo
import android.view.View
import android.view.WindowManager
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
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

@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class LiveImageLayerTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test
    fun previewMovesAbovePointingWithoutTakingFocusOrLosingState() {
        val context = RuntimeEnvironment.getApplication()
        val repository = SatelliteRepository(context, storageName = "layer-${UUID.randomUUID()}")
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
        val controller = Robolectric.buildActivity(PointingTestActivity::class.java).setup()
        val activity = controller.get()
        activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR
        var pointing by mutableStateOf(false)
        var window by mutableStateOf(DecoderWindow.WINDOW)
        var popupView: View? = null
        val radio = RadioService.radio.state.value
        val tracking = RadioService.satellites.state.value
        activity.setContent {
            ReceiverAppTheme {
                CompositionLocalProvider(LocalSatelliteOrientation provides sensor) {
                    LiveImageRoot(
                        Modifier.fillMaxSize(),
                        overlay = {
                            var marker by remember { mutableIntStateOf(0) }

                            LiveImagePopup(
                                window,
                                true,
                                true,
                                { window = DecoderWindow.MINIMIZED },
                                { window = DecoderWindow.WINDOW },
                                content = { _, _, _ ->
                                    val view = LocalView.current
                                    SideEffect { popupView = view }
                                    Text("Live image marker $marker")
                                    Button(onClick = { marker++ }) { Text("Mark frame") }
                                    Button(onClick = { window = DecoderWindow.MINIMIZED }) {
                                        Text("Minimize preview")
                                    }
                                },
                                indicator = { Text("Live image thumbnail") },
                            )
                        },
                    ) {
                        Column { PointAntennaAction { pointing = true } }
                        if (pointing)
                            AntennaPointingScreen(
                                SatelliteEntry(25544, "Pointing fixture"),
                                SatelliteData(observer = Observer(41.0, -8.0)),
                                null,
                                repository,
                            ) {
                                pointing = false
                            }
                    }
                }
            }
        }
        compose.waitForIdle()
        compose.onNodeWithText("Mark frame").performClick()
        compose.onNodeWithText("Live image marker 1").assertExists()
        compose.onNodeWithText("Point antenna").performClick()
        compose.onNodeWithTag("antenna-pointing").assertExists()
        compose.runOnIdle {
            val root = ShadowDialog.getShownDialogs().last().window!!.decorView
            org.robolectric.shadow.api.Shadow.extract<org.robolectric.shadows.ShadowViewRootImpl>(
                    org.robolectric.util.ReflectionHelpers.callInstanceMethod<Any>(
                        root,
                        "getViewRootImpl",
                    )
                )
                .callWindowFocusChanged(true)
        }
        compose.waitForIdle()
        compose.onAllNodesWithTag("live-image-window").assertCountEquals(1)
        compose.onNodeWithText("Live image marker 1").assertExists()
        var oldY = 0
        compose.runOnIdle {
            val dialog = ShadowDialog.getShownDialogs().last()
            val parameters = popupView!!.rootView.layoutParams as WindowManager.LayoutParams
            assertEquals(dialog.window!!.decorView.windowToken, parameters.token)
            assertTrue(parameters.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE != 0)
            assertEquals(0, parameters.flags and WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            oldY = parameters.y
            assertEquals(ActivityInfo.SCREEN_ORIENTATION_LOCKED, activity.requestedOrientation)
            assertEquals(1, starts)
            assertEquals(0, stops)
        }
        compose.onNodeWithContentDescription("Drag to move live image window").performTouchInput {
            swipe(center, center.copy(y = center.y - 70f))
        }
        compose.runOnIdle {
            assertTrue((popupView!!.rootView.layoutParams as WindowManager.LayoutParams).y < oldY)
        }
        compose.onNodeWithText("Minimize preview").performClick()
        compose.onNodeWithTag("live-image-indicator").assertExists()
        compose.onNodeWithText("Live image thumbnail").performClick()
        compose.onNodeWithText("Live image marker 1").assertExists()
        compose.onNodeWithText("Close").performClick()
        compose.onNodeWithTag("antenna-pointing").assertDoesNotExist()
        compose.onAllNodesWithTag("live-image-window").assertCountEquals(1)
        compose.onNodeWithText("Live image marker 1").assertExists()
        compose.runOnIdle {
            assertEquals(ActivityInfo.SCREEN_ORIENTATION_SENSOR, activity.requestedOrientation)
            assertEquals(1, stops)
            assertEquals(radio, RadioService.radio.state.value)
            assertEquals(tracking, RadioService.satellites.state.value)
        }
        sensor.close()
        controller.pause().stop().destroy()
    }
}
