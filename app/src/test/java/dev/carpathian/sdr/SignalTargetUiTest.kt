package dev.carpathian.sdr

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import dev.carpathian.sdr.core.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "w411dp-h891dp")
class SignalTargetUiTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test
    fun selectingAndCancellingKeepsTheRadioSnapshotAndDoesNotStartAnObservation() {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val radio = RadioService.radio
        val before = radio.state.value
        val revision = radio.channelCommandRevision.get()
        val observation = RadioService.signalId.state.value
        val center = 433_920_000L
        val state = before.copy(config = RadioConfig(center, 1_024_000), running = false)
        val viewport = FrequencyViewport(2f, .55f)
        val history = WaterfallHistory()
        var cancelled = 0
        try {
            activity.get().setContent {
                var showing by remember { mutableStateOf(true) }
                MaterialTheme {
                    if (showing)
                        SignalTargetDialog(
                            state,
                            center,
                            viewport,
                            state.displayLevels,
                            history,
                            6250,
                            {
                                cancelled++
                                showing = false
                            },
                        )
                }
            }
            compose.onNodeWithText("Snap on").performClick()
            compose.onNodeWithText("Snap off").assertExists()
            compose.onNodeWithContentDescription("Increase by channel step").performClick()
            compose.onNodeWithText("433.926250 MHz").assertExists()
            compose.onNodeWithContentDescription("Decrease by channel step").performClick()
            compose.onNodeWithText("433.920000 MHz").assertExists()
            compose.onNodeWithText("Identify").assertIsNotEnabled()
            compose.onNodeWithText("Cancel").performClick()
            compose.waitForIdle()
            assertEquals(1, cancelled)
            assertSame(observation, RadioService.signalId.state.value)
            assertSame(before, radio.state.value)
            assertEquals(revision, radio.channelCommandRevision.get())
            assertEquals(FrequencyViewport(2f, .55f), viewport)
        } finally {
            activity.pause().stop().destroy()
        }
    }

    @Test
    fun dragPinchAndRestoreSavedSelection() {
        val center = 433_920_000L
        val original = FrequencyViewport(2f, .55f)
        val state = RadioState(config = RadioConfig(center, 1024000))
        val history = WaterfallHistory()
        val revision = RadioService.radio.channelCommandRevision.get()
        val radioSnapshot = RadioService.radio.state.value
        fun install(screen: ComponentActivity) {
            screen.setContent {
                MaterialTheme {
                    SignalTargetDialog(
                        state,
                        center,
                        original,
                        state.displayLevels,
                        history,
                        6250,
                        {},
                    )
                }
            }
        }
        fun graph() =
            compose.onNodeWithContentDescription("Spectrum and waterfall target", substring = true)
        fun description() =
            graph().fetchSemanticsNode().config[SemanticsProperties.ContentDescription].single()
        fun scale() = graph().fetchSemanticsNode().config[SemanticsProperties.StateDescription]
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        install(activity.get())
        compose.onNodeWithText("Snap on").performClick()
        graph().performTouchInput {
            swipe(centerLeft + Offset(width * .2f, 0f), centerRight - Offset(width * .15f, 0f), 300)
        }
        val marker = description()
        assertNotEquals("Spectrum and waterfall target 433.920000 MHz", marker)
        val initial = scale()
        graph().performTouchInput {
            down(0, this.center - Offset(width * .1f, 0f))
            down(1, this.center + Offset(width * .1f, 0f))
            for (i in 1..5) {
                updatePointerTo(0, this.center - Offset(width * (.1f + .024f * i), 0f))
                updatePointerTo(1, this.center + Offset(width * (.1f + .024f * i), 0f))
                move()
            }
            up(1)
            up(0)
        }
        val zoomed = scale()
        assertNotEquals(initial, zoomed)
        assertEquals(marker, description())
        val saved = Bundle()
        activity.pause().saveInstanceState(saved).stop().destroy()
        val rotated =
            Robolectric.buildActivity(ComponentActivity::class.java)
                .create(saved)
                .start()
                .restoreInstanceState(saved)
                .postCreate(saved)
                .resume()
                .visible()
        try {
            install(rotated.get())
            compose.onNodeWithText("Snap off").assertExists()
            assertEquals(marker, description())
            assertEquals(zoomed, scale())
            assertSame(radioSnapshot, RadioService.radio.state.value)
            assertEquals(revision, RadioService.radio.channelCommandRevision.get())
            assertEquals(FrequencyViewport(2f, .55f), original)
        } finally {
            rotated.pause().stop().destroy()
        }
    }
}
