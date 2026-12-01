package dev.carpathian.sdr

import android.content.Intent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "w411dp-h891dp")
class AboutContentTest {
    @get:Rule val ui = createEmptyComposeRule()

    @Test
    fun aboutUsesInstalledVersionAndOpensTheBundledDocumentsAndProject() {
        val owner = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            owner.get().setContent { Column { AboutContent() } }
            ui.onNodeWithText("Zare ${BuildConfig.VERSION_NAME}").assertIsDisplayed()
            ui.onNodeWithText(
                    "ZAH-reh, /ˈza.re/: Romanian for horizon, the far line where the sky meets the land, and everything that lies just beyond it."
                )
                .assertIsDisplayed()
            ui.onNodeWithText("Third-party licences ›").performClick()
            ui.onNodeWithText("Third-party notices").performClick()
            awaitText("Zare licensing and third-party notices")
            ui.onNodeWithText("Back").performClick()
            ui.onNodeWithText("Apache-2.0.txt").performClick()
            awaitText("Version 2.0, January 2004")
            ui.onNodeWithText("Back").performClick()
            ui.onNodeWithText("Close").performClick()
            ui.onNodeWithText("Privacy policy ›").performClick()
            awaitText("Zare Privacy Policy")
            ui.onNodeWithText("Close").performClick()
            ui.onNodeWithText("Source code and other builds:\ngithub.com/e1ioan/Zare-SDR")
                .assertIsDisplayed()
                .performClick()
            val intent = shadowOf(owner.get()).nextStartedActivity
            assertEquals(Intent.ACTION_VIEW, intent.action)
            assertEquals("https://github.com/e1ioan/Zare-SDR", intent.dataString)
        } finally {
            owner.pause().stop().destroy()
        }
    }

    private fun awaitText(text: String) {
        ui.waitUntil(10000) {
            ui.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()
        }
    }
}
