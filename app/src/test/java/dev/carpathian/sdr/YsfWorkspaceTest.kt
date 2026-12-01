package dev.carpathian.sdr

import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "w411dp-h891dp")
class YsfWorkspaceTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test
    fun digitalVoiceWorkspaceOpensSettingsWithoutStoppingReception() {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            YsfRuntime.setEnabled(true)
            activity.get().setContent {
                MaterialTheme {
                    DigitalVoiceWorkspace("YSF", true, {}, YsfRuntime::setEnabled, RadioState())
                }
            }
            compose.onNodeWithText("Waiting for YSF").assertExists()
            compose.onNodeWithText("Calls").assertExists()
            compose.onNodeWithText("Data").performClick()
            compose.onNodeWithText("Map").assertExists()
            compose.onNodeWithContentDescription("YSF settings").performClick()
            compose.onNodeWithText("History entries", substring = true).assertExists()
            compose.onNodeWithText("Close").performClick()
            assertTrue(YsfRuntime.state.value.enabled)
        } finally {
            activity.pause().stop().destroy()
            YsfRuntime.setEnabled(false)
        }
    }
}
