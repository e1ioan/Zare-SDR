package dev.carpathian.sdr

import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import dev.carpathian.sdr.core.signalid.*
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class SignalCatalogPresentationTest {
    @get:Rule val compose = createEmptyComposeRule()

    private val db =
        SignalCatalogFile.parse(
            """{"format":"zare-signal-catalog","version":1,"title":"Test","revision":"1","entries":[{"id":"match","name":"Sample FSK","modulation":"2FSK","symbolRateBd":1200,"bandwidthHz":[5000,9000]}]}"""
                .encodeToByteArray()
        )

    @Test
    fun menuShowsImportOrReplaceAndStatusOnlyWhenOpened() {
        val state = mutableStateOf(SignalCatalogState())
        var imports = 0
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            activity.get().setContent {
                MaterialTheme { SignalCatalogMenu(SignalCatalogAccess(state.value) { imports++ }) }
            }
            val menu = compose.onNodeWithTag("signal-catalog-menu-picker")
            val action = compose.onNodeWithTag("signal-catalog-import-picker")
            menu.assertIsDisplayed()
            compose.onNodeWithText("Import database").assertDoesNotExist()
            compose.onNodeWithText("No database imported").assertDoesNotExist()
            val closedBounds = menu.fetchSemanticsNode().boundsInRoot
            menu.performClick()
            compose.onNodeWithText("No database imported").assertIsDisplayed()
            compose.onNodeWithText("Import database").assertIsDisplayed()
            action.performClick()
            assertEquals(1, imports)
            action.assertDoesNotExist()

            // Simulate a valid import, then a rejected replacement. Neither should grow the header.
            compose.runOnIdle {
                state.value = SignalCatalogState(db, message = "Database imported")
            }
            assertEquals(closedBounds, menu.fetchSemanticsNode().boundsInRoot)
            compose.onNodeWithText("1 reference signal").assertDoesNotExist()
            compose.onNodeWithText("Test · 1").assertDoesNotExist()
            menu.performClick()
            compose.onNodeWithText("Replace database").assertIsDisplayed()
            compose.onNodeWithText("1 reference signal").assertIsDisplayed()
            compose.onNodeWithText("Test · 1").assertIsDisplayed()
            compose.onNodeWithText("Database imported").assertIsDisplayed()
            compose.runOnIdle { state.value = SignalCatalogState(db, busy = true) }
            action.assertIsNotEnabled()
            compose.onNodeWithText("Importing database…").assertIsDisplayed()
            compose.runOnIdle {
                state.value = SignalCatalogState(db, message = "Import failed: invalid database")
            }
            action.assertIsEnabled()
            compose.onNodeWithText("Import failed: invalid database").assertIsDisplayed()
            action.performClick()
            assertEquals(2, imports)
            action.assertDoesNotExist()
            assertEquals(closedBounds, menu.fetchSemanticsNode().boundsInRoot)
        } finally {
            activity.pause().stop().destroy()
        }
    }

    @Test
    fun importAvailableAndReferenceMatchDoesNotOfferDecoderActivation() {
        val rate = 1_024_000
        val hz = 433_000_000L
        val f =
            SignalFeatureMeter(0.0, 7500.0)
                .finish()
                .copy(
                    family = "two-level FSK-like bursts",
                    count = 1,
                    baud = 1200.0,
                    occupiedHz = 7000.0,
                )
        val card =
            SignalCard(
                ProbePlan(rate, hz, hz, rate, 15000),
                0,
                rate.toLong(),
                rate.toLong(),
                rate.toLong(),
                0,
                0,
                0,
                f,
                emptyList(),
                false,
            )
        var imports = 0
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            activity.get().setContent {
                MaterialTheme {
                    Column {
                        SignalCatalogMenu(
                            SignalCatalogAccess(SignalCatalogState(db)) { imports++ },
                            result = true,
                        )
                        SignalCatalogCandidates(db, card)
                    }
                }
            }
            compose.onNodeWithText("Reference database candidates · not confirmed").assertExists()
            compose.onNodeWithText("Sample FSK").assertExists()
            compose
                .onNodeWithText("Reference matches do not confirm a protocol or enable a decoder.")
                .assertExists()
            compose.onNodeWithText("Open decoder", substring = true).assertDoesNotExist()
            compose.onNodeWithTag("signal-catalog-import-result").assertDoesNotExist()
            compose.onNodeWithTag("signal-catalog-menu-result").performClick()
            compose.onNodeWithTag("signal-catalog-import-result").performClick()
            assertEquals(1, imports)
        } finally {
            activity.pause().stop().destroy()
        }
    }
}
