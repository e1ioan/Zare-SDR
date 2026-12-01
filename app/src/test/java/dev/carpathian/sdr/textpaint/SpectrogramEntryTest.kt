package dev.carpathian.sdr.textpaint

import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.unit.dp
import androidx.room.Room
import dev.carpathian.sdr.*
import dev.carpathian.sdr.channels.ChannelDatabase
import dev.carpathian.sdr.core.*
import dev.carpathian.sdr.core.signalid.SignalTimeRange
import dev.carpathian.sdr.core.signalid.SpectrogramView
import dev.carpathian.sdr.core.spectrogram.BurstSpectrogram
import dev.carpathian.sdr.library.*
import java.io.File
import java.nio.file.Files
import java.util.concurrent.LinkedBlockingQueue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SpectrogramEntryTest {
    @get:Rule val ui = createEmptyComposeRule()

    private fun awaitUi(predicate: () -> Boolean) {
        try {
            ui.waitUntil(15_000) {
                org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
                    .idleFor(100, java.util.concurrent.TimeUnit.MILLISECONDS)
                ui.mainClock.advanceTimeBy(100)
                predicate()
            }
        } catch (timeout: androidx.compose.ui.test.ComposeTimeoutException) {
            throw AssertionError(
                ui.onAllNodes(isRoot()).fetchSemanticsNodes().indices.joinToString("\n") {
                    ui.onAllNodes(isRoot())[it].printToString(maxDepth = 20)
                },
                timeout,
            )
        }
    }

    private fun openAndCloseHelp() {
        ui.onNodeWithContentDescription("Spectrogram help menu").performClick()
        ui.onNodeWithText("What is this?").performClick()
        ui.onNodeWithText("Send from the first phone").assertExists()
        ui.onNodeWithText("Read on the second phone").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("Got it").performClick()
    }

    @Test fun fullWidthAndStableWhileScrubbingPortrait() = checkRedraw()

    @Test
    @Config(sdk = [33], qualifiers = "w891dp-h411dp-land")
    fun fullWidthAndStableWhileScrubbingLandscape() = checkRedraw()

    private fun checkRedraw() {
        data class Read(
            val range: SignalTimeRange,
            val answer: CompletableDeferred<BurstSpectrogram?>,
        )
        val requests = LinkedBlockingQueue<Read>()
        fun next(): Read {
            awaitUi {
                ui.waitForIdle()
                requests.isNotEmpty()
            }
            return requests.remove()
        }
        fun finish(r: Read) {
            r.answer.complete(
                BurstSpectrogram(
                    doubleArrayOf(r.range.startMs + 4),
                    8.0,
                    -500.0,
                    500.0,
                    2,
                    floatArrayOf(-3f, -18f),
                )
            )
        }
        fun has(text: String) = ui.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            activity.get().setContent {
                Box(Modifier.fillMaxSize().testTag("inspector-host"))
                ReceiverAppTheme {
                    InspectorDialog({}) {
                        InspectorRange(
                            SignalTimeRange(0.0, 5000.0),
                            SignalTimeRange(0.0, 500.0),
                            false,
                            SpectrogramView.RF,
                        ) { r, _ ->
                            val answer = CompletableDeferred<BurstSpectrogram?>()
                            requests.add(Read(r, answer))
                            answer.await()
                        }
                    }
                }
            }
            val dialog = ui.onNodeWithTag("spectrogram-dialog")
            val chart = ui.onNodeWithTag("spectrogram-chart")
            val size = dialog.getUnclippedBoundsInRoot()
            val host = ui.onNodeWithTag("inspector-host").getUnclippedBoundsInRoot()
            assertEquals(host.right - host.left, size.right - size.left)
            fun fixed() {
                assertEquals(size, dialog.getUnclippedBoundsInRoot())
                chart.assertHeightIsEqualTo(200.dp)
            }
            val slider = ui.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.SetProgress))
            fun scrub(fraction: Float) {
                slider.performSemanticsAction(SemanticsActions.SetProgress) { it(fraction) }
            }
            val initial = next()
            fixed()
            ui.onNodeWithText("Reading interval…").assertExists()
            finish(initial)
            awaitUi { !has("Reading interval…") }
            val oldAxis = "0.00 – 500.00 ms"
            ui.onNodeWithText(oldAxis).assertExists()
            openAndCloseHelp()
            ui.onNodeWithText(oldAxis).assertExists()
            assertTrue(requests.isEmpty())
            val sliderBounds = slider.getUnclippedBoundsInRoot()
            scrub(.25f)
            val superseded = next()
            ui.onNodeWithText("Updating…").assertExists()
            ui.onNodeWithText(oldAxis).assertExists()
            assertEquals(sliderBounds, slider.getUnclippedBoundsInRoot())
            fixed()
            scrub(.5f)
            val moved = next()
            assertEquals(SignalTimeRange(2250.0, 2750.0), moved.range)
            finish(moved)
            val movedAxis = "2250.00 – 2750.00 ms"
            awaitUi { has(movedAxis) && !has("Updating…") }
            finish(superseded)
            ui.onNodeWithText(movedAxis).assertExists()
            fixed()
            scrub(.75f)
            next().answer.complete(null)
            awaitUi { has("Too few measured samples. Select a longer interval.") }
            ui.onNodeWithText(movedAxis).assertDoesNotExist()
            fixed()
            scrub(1f)
            next().answer.completeExceptionally(java.io.IOException("Read failed"))
            awaitUi { has("Read failed") }
            fixed()
            scrub(0f)
            finish(next())
            awaitUi { has(oldAxis) && !has("Reading interval…") }
            fixed()
        } finally {
            activity.pause().stop().destroy()
        }
    }

    @Test
    fun createViewAndReopenThroughRecordingMenuDuringReception() {
        val root = Files.createTempDirectory("paint-entry").toFile()
        val db =
            Room.inMemoryDatabaseBuilder(
                    RuntimeEnvironment.getApplication(),
                    ChannelDatabase::class.java,
                )
                .setQueryExecutor { it.run() }
                .setTransactionExecutor { it.run() }
                .allowMainThreadQueries()
                .build()
        val repo = LibraryRepository(root, db)
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        var playbackCommands = 0
        try {
            activity.get().setContent {
                ReceiverAppTheme {
                    LibraryScreen(
                        repo,
                        ChannelCatalog(),
                        RadioState(running = true, audioRecording = true),
                        WavPlaybackState(),
                        false,
                        false,
                        "",
                        {},
                        {},
                        {},
                        { _, _, _ -> playbackCommands++ },
                        {},
                        {},
                        { playbackCommands++ },
                        { playbackCommands++ },
                        { playbackCommands++ },
                        DecodedStore.get(activity.get()),
                        {},
                    )
                }
            }
            ui.onNodeWithContentDescription("Library menu").performClick()
            ui.onNodeWithText("Create spectrogram text").performClick()
            ui.onNodeWithText("Audio WAV").assertIsSelected()
            ui.onNodeWithText("IQ center (Hz)").assertDoesNotExist()
            val input = ui.onNodeWithText("Text (up to 200 characters)")
            val sheet = ui.onNodeWithTag("spectrogram-text-sheet")
            val preview = ui.onNodeWithTag("spectrogram-text-preview")
            val ink = ui.onNodeWithTag("spectrogram-text-ink")
            val sheetHeight = sheet.getUnclippedBoundsInRoot().let { it.bottom - it.top }
            fun fixed() {
                sheet.assertHeightIsEqualTo(sheetHeight)
                preview.assertHeightIsEqualTo(88.dp)
            }
            fixed()
            input.performTextInput("CQ")
            awaitUi {
                ui.onAllNodes(hasText("Save") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
            }
            ink.assertExists()
            // Hold the debounce while changing the input. The prior ink stays visible while
            // the updated input cannot be saved under the previous plan.
            ui.mainClock.autoAdvance = false
            try {
                input.performTextReplacement("CQ test")
                ui.mainClock.advanceTimeByFrame()
                ui.onNodeWithText("Save").assertIsNotEnabled()
                ui.onNodeWithText(" · about ", substring = true).assertExists()
                ink.assertExists()
                fixed()
                input.performTextReplacement("CQ de Zare")
                ui.mainClock.advanceTimeByFrame()
                ink.assertExists()
            } finally {
                ui.mainClock.autoAdvance = true
            }
            awaitUi {
                ui.onAllNodes(hasText("Save") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
            }
            fixed()
            openAndCloseHelp()
            ui.onNodeWithText("CQ de Zare").assertExists()
            awaitUi {
                ui.onAllNodes(hasText("Save") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
            }
            ui.onNodeWithText("Save").performScrollTo().performClick()
            awaitUi { ui.onAllNodesWithText("View spectrogram").fetchSemanticsNodes().isNotEmpty() }
            sheet.assertHeightIsEqualTo(sheetHeight)
            ui.onNodeWithText("View spectrogram").performClick()
            fun plot(mode: String = "Audio") {
                awaitUi {
                    ui.onAllNodesWithText("Frozen spectrogram · $mode")
                        .fetchSemanticsNodes()
                        .isNotEmpty() &&
                        ui.onAllNodesWithText(
                                if (mode == "RF") "RF offset " else "Audio frequency ",
                                substring = true,
                            )
                            .fetchSemanticsNodes()
                            .isNotEmpty() &&
                        ui.onAllNodesWithText("Updating…").fetchSemanticsNodes().isEmpty()
                }
            }
            plot()
            ui.onNodeWithText("Later").performScrollTo().performClick()
            ui.onNodeWithText("Zoom in").performScrollTo().performClick()
            plot()
            ui.onNodeWithText("Close").performClick()
            ui.onNodeWithContentDescription("Actions for CQ de Zare - Spectro WAV").performClick()
            ui.onNodeWithText("View spectrogram").performClick()
            plot()
            // The Linux JNI integration run supplies ordinary recordings made by RecordingChecks.
            System.getenv("ZARE_PAINT_RECORDINGS")?.let { folder ->
                ui.onNodeWithText("Close").performClick()
                for ((name, label, mode) in
                    listOf(
                        Triple("unrelated-44100.wav", "Ordinary WAV", "Audio"),
                        Triple("ordinary-CU8.sigmf", "Ordinary IQ", "RF"),
                    )) {
                    val iq = mode == "RF"
                    val dir = File(root, if (iq) "iq" else "audio").also { it.mkdirs() }
                    val file = File(folder, name).copyTo(File(dir, name))
                    runBlocking {
                        repo.refresh()
                        val row =
                            db.library().all().single {
                                it.path == file.relativeTo(root).invariantSeparatorsPath
                            }
                        repo.edit(row.id, label, "", null)
                    }
                    val actions = "Actions for $label"
                    awaitUi {
                        ui.onAllNodesWithContentDescription(actions)
                            .fetchSemanticsNodes()
                            .isNotEmpty()
                    }
                    ui.onNodeWithContentDescription(actions).performClick()
                    ui.onNodeWithText("View spectrogram").performClick()
                    plot(mode)
                    if (iq) {
                        ui.onNodeWithText("Next segment").performScrollTo().performClick()
                        ui.onNodeWithText("FM audio").performScrollTo().performClick()
                        plot("FM audio")
                        ui.onNodeWithText("AM audio").performScrollTo().performClick()
                        plot("AM audio")
                    }
                    ui.onNodeWithText("Close").performClick()
                }
            }
            assertEquals(0, playbackCommands)
        } finally {
            activity.pause().stop().destroy()
            db.close()
            root.deleteRecursively()
        }
    }
}
