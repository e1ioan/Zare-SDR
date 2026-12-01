package dev.carpathian.sdr

import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import dev.carpathian.sdr.core.KnownBands
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "w411dp-h891dp")
class BandRegionUiTest {
    @get:Rule val compose = createEmptyComposeRule()

    @After
    fun reset() {
        KnownBands.configure(KnownBands.defaults)
        BandDisplayState.bands = KnownBands.defaults
    }

    @Test
    fun cancelAndApplyAreDistinctAndUserBandCanBeDeletedAndRecovered() {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            val host = activity.get()
            val store = EditableBands(host.getSharedPreferences("region-ui", 0))
            val custom =
                KnownBands.defaults
                    .first()
                    .copy(
                        id = "mine",
                        band = KnownBands.defaults.first().band.copy(label = "Coast"),
                    )
            store.save(custom)
            var tuneRequests = 0
            host.setContent {
                MaterialTheme {
                    Column { BandsList(store, false, true) { _, _ -> tuneRequests++ } }
                }
            }
            fun button(text: String) = compose.onNodeWithText(text)
            button("Band regions").performClick()
            button("Original Zare bands").performClick()
            button("Worldwide").performClick()
            button("Cancel").performClick()
            compose.runOnIdle { assertEquals(8, store.entries.size) }
            button("Band regions").performClick()
            button("Original Zare bands").performClick()
            button("Worldwide").performClick()
            compose
                .onNode(hasScrollToIndexAction() and hasAnyAncestor(isDialog()))
                .performScrollToKey("brazil")
            button("Brazil").performClick()
            button("Apply").performClick()
            compose.runOnIdle { assertEquals(45, store.entries.size) }
            button("Band regions").performClick()
            button("Worldwide").performClick()
            compose
                .onNode(hasScrollToIndexAction() and hasAnyAncestor(isDialog()))
                .performScrollToKey("brazil")
            button("Brazil").performClick()
            button("Apply").performClick()
            button("My bands").assertIsDisplayed()
            button("Coast").assertIsDisplayed()
            compose.onNodeWithContentDescription("Band menu").performClick()
            button("Delete band").performClick()
            button("Undo").performClick()
            button("Coast").assertIsDisplayed()
            compose.runOnIdle {
                assertEquals(listOf(custom), store.entries)
                assertEquals(0, tuneRequests)
            }
        } finally {
            activity.pause().stop().destroy()
        }
    }

    @Test
    fun restoreFromBandListOrRegionDialogDoesNotTuneAndDialogCancelDoesNotWrite() {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            val host = activity.get()
            val prefs = host.getSharedPreferences("region-ui-restore", 0)
            val store = EditableBands(prefs)
            val band = store.entries.first()
            store.delete(band)
            var tunes = 0
            host.setContent {
                MaterialTheme { Column { BandsList(store, false, true) { _, _ -> tunes++ } } }
            }
            fun button(text: String) = compose.onNodeWithText(text)
            button("Restore deleted built-in bands (1)").performClick()
            compose.runOnIdle {
                assertEquals(band, store.entries.first())
                store.delete(band)
            }
            button("Band regions").performClick()
            compose
                .onNode(
                    hasText("Restore deleted built-in bands (1)") and hasAnyAncestor(isDialog())
                )
                .performClick()
            button("Cancel").performClick()
            compose.runOnIdle { assertEquals(1, EditableBands(prefs).deletedPresetCount) }
            button("Band regions").performClick()
            compose
                .onNode(
                    hasText("Restore deleted built-in bands (1)") and hasAnyAncestor(isDialog())
                )
                .performClick()
            button("Apply").performClick()
            compose.runOnIdle {
                assertEquals(0, store.deletedPresetCount)
                assertEquals(KnownBands.defaults, EditableBands(prefs).entries)
                assertEquals(0, tunes)
            }
        } finally {
            activity.pause().stop().destroy()
        }
    }
}
