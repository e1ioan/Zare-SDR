package dev.carpathian.sdr

import androidx.activity.ComponentActivity
import androidx.activity.ComponentDialog
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import dev.carpathian.sdr.core.decoders.M17KeyProfile
import dev.carpathian.sdr.core.decoders.voice.VoiceKeySpec
import java.io.File
import javax.crypto.spec.SecretKeySpec
import kotlin.io.path.createTempDirectory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "w411dp-h891dp")
class M17KeyEditorTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test
    fun m17PickerShowsSixProfilesAndMasksTheSeed() {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            activity.get().setContent {
                MaterialTheme { DmrKeysPanel(true, null, {}, m17 = true) {} }
            }
            compose.onNodeWithText("Add key").performClick()
            compose.onNodeWithText("Algorithm: M17 AES · 256-bit").performClick()
            M17KeyProfile.entries.forEach { compose.onNodeWithText(it.label).assertExists() }
            compose.onNodeWithText(M17KeyProfile.SCRAMBLER_16.label).performClick()
            compose.onNodeWithText("Key ID · 0–255").assertDoesNotExist()
            compose
                .onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.Password))
                .performTextInput("a7")
        } finally {
            activity.pause().stop().destroy()
        }
    }

    private val masked = SemanticsMatcher.keyIsDefined(SemanticsProperties.Password)

    private fun closePanelContaining(marker: SemanticsMatcher) {
        val panel = isDialog() and hasAnyDescendant(marker)
        compose.onNode(hasText("Close") and hasAnyAncestor(panel)).performClick()
    }

    @Test
    fun gearOpensItsOwnSettingsDialogAndCloseReturnsToTheSelectedTab() = checkSettingsNavigation()

    @Test
    @Config(qualifiers = "w700dp-h320dp-land")
    fun settingsAndKeyNavigationAlsoWorkInLandscape() = checkSettingsNavigation()

    private fun checkSettingsNavigation() {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            M17Runtime.setEnabled(true)
            activity.get().setContent {
                MaterialTheme {
                    DigitalVoiceWorkspace("M17", true, {}, M17Runtime::setEnabled, RadioState())
                }
            }
            compose.onNodeWithText("Data").performClick()
            compose.onNodeWithText("Select M17 key…").assertDoesNotExist()
            compose.onNodeWithContentDescription("M17 settings").performClick()
            val settings = hasText("M17 settings")
            compose
                .onNode(isDialog() and hasAnyDescendant(settings))
                .assert(!hasAnyDescendant(hasText("Calls")))
            compose.onNodeWithText("History entries", substring = true).assertExists()
            compose.onNodeWithText("Select M17 key…").performClick()
            compose.onNodeWithText("M17 keys").assertExists()
            compose.onNodeWithText("Add key").performClick()
            closePanelContaining(masked)
            compose.runOnIdle {
                val picker = ShadowDialog.getShownDialogs().last { it.isShowing } as ComponentDialog
                picker.onBackPressedDispatcher.onBackPressed()
            }
            compose.onNodeWithText("M17 keys").assertDoesNotExist()
            compose.onNodeWithText("Select M17 key…").assertIsDisplayed()
            closePanelContaining(settings)
            compose.onNodeWithText("History entries", substring = true).assertDoesNotExist()
            compose.onNodeWithText("Data").assertIsSelected()
            assertTrue(M17Runtime.state.value.enabled)
        } finally {
            activity.pause().stop().destroy()
            M17Runtime.setEnabled(false)
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(qualifiers = "w320dp-h700dp-port-mdpi")
    fun longAesKeyFitsOnANarrowScreenAtLargeFontScale() {
        val previousScale = RuntimeEnvironment.getApplication().resources.configuration.fontScale
        RuntimeEnvironment.setFontScale(1.5f)
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            activity.get().setContent {
                MaterialTheme { DmrKeysPanel(true, null, {}, m17 = true) {} }
            }
            compose.onNodeWithText("Add key").performClick()
            val key = compose.onNode(masked)
            val name = compose.onNode(hasSetTextAction() and !masked)
            val bounds = key.getUnclippedBoundsInRoot()
            val fieldWidth = bounds.right - bounds.left
            assertTrue("Field width $fieldWidth", fieldWidth in 200.dp..320.dp)
            val nameBounds = name.getUnclippedBoundsInRoot()
            assertEquals(nameBounds.left, bounds.left)
            assertEquals(nameBounds.right, bounds.right)
            val label = compose.onNodeWithText("Key", useUnmergedTree = true)
            val labelBounds = label.getUnclippedBoundsInRoot()
            assertTrue(labelBounds.left >= bounds.left && labelBounds.right <= bounds.right)
            val help =
                compose.onNodeWithText("1–64 hex digits", substring = true, useUnmergedTree = true)
            help.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { measure ->
                val layouts = mutableListOf<TextLayoutResult>()
                assertTrue(measure(layouts))
                val layout = layouts.single()
                assertEquals(1.5f, layout.layoutInput.density.fontScale, 0.01f)
                assertTrue(
                    "Help text produced ${layout.lineCount} lines at ${layout.size}",
                    layout.lineCount > 1,
                )
                assertFalse(layout.hasVisualOverflow)
            }
            key.performTextInput("ab".repeat(32))
            val text = key.fetchSemanticsNode().config[SemanticsProperties.EditableText].text
            assertEquals(64, text.length)
            assertFalse(text.contains("ab"))
            compose.onNodeWithText("Save").performScrollTo().assertIsDisplayed()
        } finally {
            activity.pause().stop().destroy()
            RuntimeEnvironment.setFontScale(previousScale)
        }
    }

    @Test
    fun dmrEditKeepsTheSavedKeyBlankAndShowsReplacementHelp() {
        val directory = createTempDirectory().toFile()
        val file = File(directory, "test-vault.json")
        val vault = DmrKeyStore(file) { SecretKeySpec(ByteArray(16), "AES") }
        val row = vault.save(null, "Dialog test", 17, ByteArray(32) { 42 }, VoiceKeySpec.AES_256)
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            activity.get().setContent {
                MaterialTheme { DmrKeysPanel(true, null, {}, store = vault) {} }
            }
            compose.waitUntil {
                compose
                    .onAllNodesWithText("Dialog test", substring = true)
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }
            compose.onNodeWithText("⋮").performClick()
            compose.onNodeWithText("Edit").performClick()
            compose.onNodeWithText("New key", useUnmergedTree = true).assertExists()
            compose
                .onNodeWithText("Leave blank to keep the saved key.", useUnmergedTree = true)
                .assertExists()
            compose
                .onNodeWithText("1–64 hex digits", substring = true, useUnmergedTree = true)
                .assertExists()
            assertEquals(
                "",
                compose
                    .onNode(masked)
                    .fetchSemanticsNode()
                    .config[SemanticsProperties.EditableText]
                    .text,
            )
            compose.onNodeWithText("Name").performTextReplacement("Renamed test")
            compose.onNodeWithText("Save").performScrollTo().performClick()
            compose.waitUntil(5_000) {
                vault.entries.value.any { it.id == row.id && it.name == "Renamed test" }
            }
            val loaded = vault.load(row.id).second
            try {
                org.junit.Assert.assertArrayEquals(ByteArray(32) { 42 }, loaded)
            } finally {
                loaded.fill(0)
            }
        } finally {
            activity.pause().stop().destroy()
            directory.deleteRecursively()
        }
    }
}
