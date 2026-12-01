package dev.carpathian.sdr

import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import dev.carpathian.sdr.core.satellite.pointing.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE, qualifiers = "w400dp-h800dp-mdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class PointingAlignmentPageTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val sensor =
        SatelliteOrientation(
            true,
            PointingPose(
                Rotation(listOf(1.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0)),
                1_000_000_000,
                3,
            ),
        )

    @Test
    fun portraitHasLargeBottomActionDelayChoicesAndCancelableCountdown() {
        val activity = Robolectric.buildActivity(PointingTestActivity::class.java).setup()
        var seconds by mutableIntStateOf(5)
        var busy by mutableStateOf(false)
        var countdown by mutableStateOf<Int?>(null)
        var canMeasure by mutableStateOf(true)
        var saving by mutableStateOf(false)
        var starts = 0
        var cancels = 0
        activity.get().setContent {
            MaterialTheme {
                PointingAlignmentPage(
                    "Moon",
                    "Moon",
                    CalibrationReference(112.0, 21.2),
                    sensor,
                    1_100_000_000,
                    false,
                    {},
                    seconds,
                    { seconds = it },
                    busy,
                    saving,
                    countdown,
                    canMeasure,
                    {
                        starts++
                        busy = true
                        countdown = seconds.takeIf { it > 0 }
                    },
                    {
                        cancels++
                        busy = false
                        countdown = null
                    },
                )
            }
        }
        val action = compose.onNodeWithTag("pointing-measure")
        action.assertIsDisplayed().assertHeightIsAtLeast(112.dp).assertWidthIsAtLeast(280.dp)
        val button = action.getUnclippedBoundsInRoot()
        val page = compose.onNodeWithTag("pointing-alignment-page").getUnclippedBoundsInRoot()
        assertEquals(page.bottom.value, button.bottom.value, 1f)
        compose.onNodeWithTag("pointing-delay-5").assertIsSelected()
        compose.onNodeWithTag("pointing-delay-3").performClick()
        compose.onNodeWithText("Calibrate in 3 seconds").assertExists()
        action.performClick()
        assertEquals(1, starts)
        compose.onNodeWithTag("pointing-calibration-countdown").assertTextEquals("3")
        compose.onNodeWithTag("pointing-delay-0").assertIsNotEnabled()
        compose.runOnIdle { canMeasure = false }
        action.assertIsEnabled().performClick()
        assertEquals(1, cancels)
        action.assertIsNotEnabled()
        compose.runOnIdle { canMeasure = true }
        compose.onNodeWithTag("pointing-delay-0").performClick()
        compose.onNodeWithText("Measure and save").assertExists()
        action.performClick()
        compose.onNodeWithText("Measuring · hold steady…").assertExists()
        compose.runOnIdle { saving = true }
        action.assertIsNotEnabled()
        activity.pause().stop().destroy()
    }

    @Test
    @Config(qualifiers = "w800dp-h400dp-land-mdpi")
    fun landscapeWithLargeFontsKeepsActionReachable() {
        val activity = Robolectric.buildActivity(PointingTestActivity::class.java).setup()
        activity.get().setContent {
            MaterialTheme {
                CompositionLocalProvider(
                    LocalDensity provides Density(LocalDensity.current.density, 1.8f)
                ) {
                    PointingAlignmentPage(
                        "Moon",
                        "Moon",
                        CalibrationReference(112.0, 21.2),
                        sensor,
                        1_100_000_000,
                        false,
                        {},
                        5,
                        {},
                        false,
                        false,
                        null,
                        true,
                        {},
                        {},
                    )
                }
            }
        }
        compose
            .onNodeWithTag("pointing-measure")
            .performScrollTo()
            .assertIsDisplayed()
            .assertHeightIsAtLeast(88.dp)
        activity.pause().stop().destroy()
    }
}
