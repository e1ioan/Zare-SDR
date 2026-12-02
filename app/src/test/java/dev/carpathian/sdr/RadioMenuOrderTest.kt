package dev.carpathian.sdr

import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import dev.carpathian.sdr.core.WavPlaybackState
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "w411dp-h891dp")
class RadioMenuOrderTest {
    @get:Rule val ui = createEmptyComposeRule()

    @Test
    fun primaryActionsAndSpectrogramSubmenu() {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            activity.get().setContent {
                ReceiverHeader(
                    "Receiver",
                    RadioState(),
                    WavPlaybackState(),
                    false,
                    false,
                    false,
                    {},
                    null,
                    {},
                    {},
                    {},
                    onFoxHunt = {}, // component:foxhunt:line
                )
            }
            ui.onNodeWithContentDescription("Receiver menu").performClick()
            val rows =
                listOf(
                    "Identify signal",
                    "Decoders",
                    FAVORITES_SCAN_PANEL,
                    "Fox hunt", // component:foxhunt:line
                    "RF gain / SQL",
                )
            val tops = rows.map { ui.onNodeWithText(it).fetchSemanticsNode().boundsInRoot.top }
            assertTrue(tops.zipWithNext().all { (a, b) -> a < b })
            val spectrogram = ui.onNodeWithText("Spectrogram")
            spectrogram.assertDoesNotExist()
            ui.onNodeWithText("Decoders").performClick()
            ui.onNodeWithText("Detect spectrogram text").assertDoesNotExist()
            spectrogram.performScrollTo().assertIsDisplayed()
            val lastDecoder = ui.onNodeWithText(decoderLabel("BALLOON"))
            assertTrue(
                lastDecoder.fetchSemanticsNode().boundsInRoot.top <
                    spectrogram.fetchSemanticsNode().boundsInRoot.top
            )
            spectrogram.performClick()
            ui.onNodeWithText("Detect spectrogram text").assertIsDisplayed().assertIsNotEnabled()
            ui.onNodeWithText("Auto-save spectrogram WAV").assertIsDisplayed().assertIsNotEnabled()
        } finally {
            activity.pause().stop().destroy()
        }
    }

    // component:foxhunt:begin

    @Test
    fun foxHuntOpensFromTheMainMenuWithoutRadioCommands() {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        var opened = 0
        var other = 0
        try {
            activity.get().setContent {
                ReceiverHeader(
                    "Receiver",
                    RadioState(),
                    WavPlaybackState(),
                    false,
                    false,
                    false,
                    { other++ },
                    null,
                    { other++ },
                    { other++ },
                    { other++ },
                    onFoxHunt = { opened++ },
                )
            }
            ui.onNodeWithContentDescription("Receiver menu").performClick()
            ui.onNodeWithText("Fox hunt").performClick()
            assertEquals(1, opened)
            assertEquals(0, other)
            ui.onNodeWithText("Fox hunt").assertDoesNotExist()
        } finally {
            activity.pause().stop().destroy()
        }
    }
    // component:foxhunt:end
}
