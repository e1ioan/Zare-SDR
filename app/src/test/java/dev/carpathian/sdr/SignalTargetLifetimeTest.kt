package dev.carpathian.sdr

import android.os.Bundle
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import dev.carpathian.sdr.core.*
import dev.carpathian.sdr.core.signalid.ProbePlan
import dev.carpathian.sdr.core.signalid.SignalFeatureMeter
import dev.carpathian.sdr.core.signalid.SignalPlot
import dev.carpathian.sdr.core.signalid.SignalProof
import dev.carpathian.sdr.core.signalid.SignalTimeRange
import dev.carpathian.sdr.core.signalid.Strength
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "w411dp-h891dp")
class SignalTargetLifetimeTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val rf = 162_000_000L
    private val rate = 1_024_000
    private val held =
        mutableStateOf(
            RadioState(
                config = RadioConfig(rf, rate),
                sourceId = 41,
                running = true,
                channelOffsetHz = -21000,
                replay = true,
            )
        )
    private var stamp by
        mutableStateOf(SignalTargetInput(41, rf, rate, rate, rf - 21000, 7, 12, 0, TargetIq.READY))
    private val epoch = AtomicLong(7)
    private val seek = AtomicLong()
    private var clickInput: SignalTargetInput? = null
    private val requests = mutableListOf<Triple<SignalTargetInput, Long, Int>>()
    private val history = WaterfallHistory()
    private var commands = 0
    private var receiverVisible by mutableStateOf(true)
    private var showObservationOnIdentify = false
    private val host =
        object : SignalTargetHost {
            override val workspace = SignalTargetWorkspace()

            override fun targetInput(st: RadioState) = stamp

            override fun identifySelection(
                input: SignalTargetInput,
                hz: Long,
                width: Int,
            ): SignalTargetInput? {
                val latest = clickInput ?: stamp
                if (
                    input.invalidation(latest) != null ||
                        latest.status != TargetIq.READY ||
                        !latest.fits(hz, width)
                )
                    return latest
                requests += Triple(latest, hz, width)
                if (showObservationOnIdentify)
                    RadioService.signalId.state.value =
                        IdentifyView(
                            requests.size.toLong(),
                            hz,
                            latest.source,
                            latest.revision,
                            latest.epoch,
                            "Listening",
                            working = true,
                            input = latest,
                        )
                return null
            }
        }

    private fun install(activity: ComponentActivity) {
        activity.setContent {
            CompositionLocalProvider(LocalSignalTargetHost provides host) {
                MaterialTheme {
                    val st = held.value
                    if (receiverVisible)
                        ReceiverScreen(
                            state = st,
                            source = "IQ replay",
                            frequencyHz = rf + st.channelOffsetHz,
                            starting = false,
                            busy = false,
                            viewport = FrequencyViewport(),
                            levels = st.displayLevels,
                            smoothing = true,
                            history = history,
                            fine = false,
                            onFineChange = {},
                            onGestureStart = {},
                            onGraphAction = { _, _ -> commands++ },
                            onFrequency = { commands++ },
                            onStep = { commands++ },
                            onTransform = { _, _ -> commands++ },
                            onTune = { commands++ },
                            onStart = { commands++ },
                            onStop = { commands++ },
                            onCancelStart = {},
                            onRecord = { commands++ },
                            onUndo = { commands++ },
                            canUndo = false,
                            onVolume = {},
                            onMute = {},
                            onLockChange = {},
                            onPanel = { commands++ },
                            onMode = { commands++ },
                            stations = emptyList(),
                            step = 6250,
                            onStepChange = {},
                            wav = WavPlaybackState(),
                            onSaveChannel = {},
                            canSave = false,
                            onNavigate = {},
                            onDigit = { commands++ },
                            onQuick = {},
                            gainLabel = "",
                            rds = RdsState(),
                            activeDecoder = null,
                            decoderStatus = "",
                            onOpenDecoder = { commands++ },
                            notificationBlocked = false,
                            onEnableNotifications = {},
                            channelControls = {},
                        )
                }
            }
        }
    }

    private fun open(menu: Boolean) {
        if (menu) compose.onNodeWithContentDescription("Receiver menu").performClick()
        else {
            val plot = compose.onNodeWithContentDescription("Frequency spectrum.", substring = true)
            plot.performTouchInput { down(Offset(width * .47f, height * .52f)) }
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(850, TimeUnit.MILLISECONDS)
            plot.performTouchInput {
                advanceEventTime(850)
                up()
            }
        }
        compose.onNodeWithText("Identify signal").performClick()
        compose.onNodeWithText("Identify").assertIsEnabled()
    }

    private fun graph() =
        compose.onNodeWithContentDescription("Spectrum and waterfall target", substring = true)

    @Test
    fun recordingEntryWaitsForNewReplayAndStartsAtSavedListeningFrequency() {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val recording =
            stamp.copy(
                source = 42,
                center = 446_180_000L,
                listening = 446_192_500L,
                epoch = 8,
                status = TargetIq.STARTING,
            )
        try {
            install(activity.get())
            compose.runOnIdle { host.workspace.openRecording(recording) }
            graph().assertDoesNotExist()
            compose.runOnIdle {
                stamp = recording
                held.value =
                    held.value.copy(
                        sourceId = recording.source,
                        config = RadioConfig(recording.center, rate),
                        channelOffsetHz = 12_500,
                        replay = true,
                    )
            }
            graph().assertIsDisplayed()
            compose.onNodeWithText("446.192500 MHz").assertExists()
            compose.onNodeWithText("Identify").assertIsNotEnabled()
            compose.runOnIdle { stamp = recording.copy(status = TargetIq.READY) }
            compose.onNodeWithText("Identify").assertIsEnabled()
            compose.onNodeWithText("Identify").performClick()
            assertEquals(recording.listening, requests.single().second)
            assertEquals(recording.source, requests.single().first.source)
            assertEquals(0, commands)
        } finally {
            activity.pause().stop().destroy()
        }
    }

    private fun marker() =
        graph().fetchSemanticsNode().config[SemanticsProperties.ContentDescription].single()

    private fun geometry() =
        graph().fetchSemanticsNode().config[SemanticsProperties.StateDescription]

    private fun slider() = compose.onNodeWithContentDescription("Selection width")

    private fun exact(value: String) {
        val shown = slider().fetchSemanticsNode().config[SemanticsProperties.StateDescription]
        compose
            .onNodeWithText(shown)
            .assertIsDisplayed()
            .performSemanticsAction(SemanticsActions.OnClick)
        compose.onNode(hasSetTextAction()).performTextReplacement(value)
        compose.onNodeWithText("Apply").performClick()
    }

    private fun advanceReceiverTime(millis: Long) {
        // Peak ages use the Android clock, while Compose schedules the chip refresh.
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(millis, TimeUnit.MILLISECONDS)
        compose.mainClock.advanceTimeBy(millis)
    }

    @Test
    fun frozenEnvelopeZoneCanMoveResizeAndSurvivesAnalysisToggle() {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val owner = RadioService.signalId
        try {
            val meter = SignalFeatureMeter(0.0, 7500.0)
            meter.push(FloatArray(6400 * 4) { if (it % 2 == 0) .7f else 0f }, 6400)
            val features =
                meter
                    .finish()
                    .copy(
                        power = SignalPlot(0.0, 1.0, FloatArray(101) { -20f }, "dB"),
                        envelope = SignalPlot(0.0, .25, FloatArray(401) { -20f }, "dB"),
                        selectedStartMs = 30.0,
                        selectedWidthMs = 30.0,
                    )
            val target = rf - 21000
            val card =
                SignalCard(
                    ProbePlan(rate, rf, target, rate, 26998),
                    0,
                    rate.toLong(),
                    rate.toLong(),
                    rate.toLong(),
                    0,
                    0,
                    0,
                    features,
                    emptyList(),
                    false,
                )
            held.value = held.value.copy(running = false)
            owner.state.value = IdentifyView(392, target, 41, 0, 0, "", card)
            install(activity.get())
            val chart = compose.onNodeWithTag("signal-envelope-selection").performScrollTo()
            fun range(): SignalTimeRange {
                val description =
                    chart.fetchSemanticsNode().config[SemanticsProperties.StateDescription]
                val parts =
                    description.removeSuffix(" milliseconds").split(" to ").map(String::toDouble)
                return SignalTimeRange(parts[0], parts[1])
            }
            val before = range()
            assertEquals(SignalTimeRange(30.0, 60.0), before)
            chart.performTouchInput {
                swipe(Offset(width * .45f, center.y), Offset(width * .55f, center.y), 300)
            }
            val moved = range()
            assertTrue(moved.startMs > before.startMs)
            assertEquals(before.widthMs, moved.widthMs, .02)
            chart.performTouchInput {
                swipe(
                    Offset(width * (moved.endMs / 100).toFloat(), center.y),
                    Offset(width * .95f, center.y),
                    300,
                )
            }
            val wider = range()
            assertTrue(wider.widthMs > moved.widthMs)
            chart.performTouchInput {
                swipe(
                    Offset(width * (wider.startMs / 100).toFloat(), center.y),
                    Offset(width * .6f, center.y),
                    300,
                )
            }
            val narrower = range()
            assertTrue(narrower.widthMs < wider.widthMs)
            compose.onNodeWithText("Envelope in selected range").assertExists()
            compose.onNodeWithText("dB power").performScrollTo().performClick()
            compose.onNodeWithText("Linear power").assertExists()
            compose.onNodeWithText("Robust scale").performScrollTo().performClick()
            compose.onNodeWithText("Full scale").assertExists()
            compose.onNodeWithText("AM audio").performScrollTo().performClick().assertIsSelected()
            chart.performScrollTo()
            assertEquals(narrower, range())
            val frame = compose.onNodeWithTag("signal-id-result")
            val compact = frame.fetchSemanticsNode().boundsInRoot
            val maximize = compose.onNodeWithTag("signal-id-maximize")
            val catalogMenu = compose.onNodeWithTag("signal-catalog-menu-result")
            catalogMenu.assertIsDisplayed()
            maximize.performClick()
            compose.onNodeWithText("Restore").assertExists()
            catalogMenu.assertIsDisplayed()
            val large = frame.fetchSemanticsNode().boundsInRoot
            assertTrue(large.height > compact.height)
            assertTrue(large.width > compact.width)
            chart.performScrollTo()
            assertEquals(narrower, range())
            compose.onNodeWithText("Linear power").assertExists()
            compose.onNodeWithText("Full scale").assertExists()
            compose.onNodeWithText("AM audio").assertIsSelected()
            maximize.performClick()
            compose.onNodeWithText("Maximize").assertExists()
            maximize.performClick()
            compose.runOnIdle {
                org.robolectric.shadows.ShadowDialog.getLatestDialog().onBackPressed()
            }
            compose.onNodeWithText("Maximize").assertExists()
            chart.performScrollTo()
            assertEquals(narrower, range())
            compose.onNodeWithText("Hide signal analysis").performScrollTo().performClick()
            compose.onNodeWithText("Signal analysis").performScrollTo().performClick()
            compose.onNodeWithText("Linear power").assertExists()
            compose.onNodeWithText("Full scale").assertExists()
            compose.onNodeWithText("AM audio").assertIsSelected()
            compose.onNodeWithText("Auto").performScrollTo().performClick().assertIsNotEnabled()
            chart.performScrollTo()
            assertEquals(narrower, range())
            assertSame(card, owner.state.value?.card)
            assertTrue(requests.isEmpty())
            assertEquals(0, commands)
        } finally {
            owner.dismiss()
            activity.pause().stop().destroy()
        }
    }

    @Test
    @Config(sdk = [33], qualifiers = "w891dp-h411dp-land")
    fun frozenEnvelopeMaximizeAndRestoreInLandscape() {
        frozenEnvelopeZoneCanMoveResizeAndSurvivesAnalysisToggle()
    }

    @Test
    fun nexusProofUsesTheExistingIsmReceiveCenter() {
        val center = 433_920_000L
        val target = 433_920_719L
        val sampleRate = 2_000_000
        val st =
            RadioState(
                config = RadioConfig(center, sampleRate),
                running = true,
                rsp = true,
                pooledIq = true,
                iqFormat = SampleFormat.CS16_LE,
                sourceCapabilities = RspSource.RSP1B_CAPABILITIES,
            )
        val proof =
            SignalProof(
                "ISM",
                "Nexus-TH",
                Strength.SYNC,
                "matching structured sensor repeats",
                1,
                0,
                1,
                target,
            )
        val features = SignalFeatureMeter(0.0, 7500.0).finish().copy(occupiedHz = 11000.0)
        val card =
            SignalCard(
                ProbePlan(sampleRate, center, target, st.usableBandwidthHz, 46500),
                0,
                5L * sampleRate,
                5L * sampleRate,
                5L * sampleRate,
                0,
                0,
                0,
                features,
                listOf(proof),
                false,
            )
        val view = IdentifyView(1, target, 41, 0, 0, "", card)
        val action = signalIdDecoderChange(view, proof, st, activationReason = null)
        assertNull(action.reason)
        assertEquals(center, action.frequencyHz)
        assertEquals(0, action.offset)
        assertTrue(action.description.contains("Open ISM decoder for Nexus-TH"))
        assertFalse(action.description.contains("Tune the listening channel"))
        val offsetAction =
            signalIdDecoderChange(
                view,
                proof,
                st.copy(channelOffsetHz = 15000),
                activationReason = null,
            )
        assertNull(offsetAction.reason)
        assertEquals(0, offsetAction.offset)
        assertTrue(offsetAction.description.contains("Tune the listening channel"))
        assertEquals(
            "Radio locked. Hold to unlock.",
            signalIdDecoderChange(
                    view,
                    proof,
                    st.copy(tuningLocked = true),
                    activationReason = null,
                )
                .reason,
        )
        assertEquals(
            "IQ source changed.",
            signalIdDecoderChange(view, proof, st, activationReason = "IQ source changed.").reason,
        )
        val far = target + 200000
        val farView = view.copy(target = far, card = card.copy(plan = card.plan.copy(target = far)))
        val farAction =
            signalIdDecoderChange(farView, proof.copy(rfHz = far), st, activationReason = null)
        assertNull(farAction.reason)
        assertEquals(far, farAction.centerHz)
        assertEquals(far, farAction.frequencyHz)
        assertEquals(0, farAction.offset)
        assertTrue(farAction.description.contains("Retune the receiver center"))
        val narrow =
            signalIdDecoderChange(view, proof.copy(decoder = "DMR"), st, activationReason = null)
        assertEquals(target, narrow.frequencyHz)
        assertEquals(719, narrow.offset)
    }

    @Test
    fun catalogMenuIsInHeaderAndDoesNotMoveTargetOrWidthSlider() {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            install(activity.get())
            open(true)
            val menu = compose.onNodeWithTag("signal-catalog-menu-picker")
            menu.assertIsDisplayed()
            compose.onNodeWithText("Import database").assertDoesNotExist()
            compose.onNodeWithText("Replace database").assertDoesNotExist()
            val bounds = graph().fetchSemanticsNode().boundsInRoot
            val sliderBounds = slider().fetchSemanticsNode().boundsInRoot
            val selection = marker()
            val widthAndZoom = geometry()
            val titleBounds =
                compose.onNodeWithText("Identify signal").fetchSemanticsNode().boundsInRoot
            val menuBounds = menu.fetchSemanticsNode().boundsInRoot
            assertTrue(menuBounds.left >= titleBounds.right)
            assertTrue(menuBounds.top <= titleBounds.bottom)
            menu.performClick()
            compose.onNodeWithTag("signal-catalog-import-picker").assertIsDisplayed()
            assertEquals(bounds, graph().fetchSemanticsNode().boundsInRoot)
            assertEquals(sliderBounds, slider().fetchSemanticsNode().boundsInRoot)
            assertEquals(selection, marker())
            assertEquals(widthAndZoom, geometry())
            assertTrue(requests.isEmpty())
            assertEquals(0, commands)
        } finally {
            activity.pause().stop().destroy()
        }
    }

    @Test
    @Config(sdk = [33], qualifiers = "w891dp-h411dp-land")
    fun catalogMenuIsInHeaderInLandscape() {
        catalogMenuIsInHeaderAndDoesNotMoveTargetOrWidthSlider()
    }

    @Test
    fun peaksAppearAndExpireWithoutMovingTheGraphsOrWidthSlider() {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            install(activity.get())
            open(true)
            val bounds = graph().fetchSemanticsNode().boundsInRoot
            val sliderBounds = slider().fetchSemanticsNode().boundsInRoot
            val chip = compose.onNodeWithText("161.979000 MHz · -35 dBFS")
            chip.assertDoesNotExist()
            repeat(15) { i ->
                compose.runOnIdle {
                    val frame = FloatArray(2048) { -100f }
                    for (j in -4..4) frame[982 + j] = -35f - kotlin.math.abs(j) * 2.5f
                    held.value =
                        held.value.copy(
                            bins = frame,
                            spectrumBins = frame,
                            samples = (i + 1L) * rate / 10,
                        )
                }
                advanceReceiverTime(100)
            }
            chip.assertExists()
            assertEquals(bounds, graph().fetchSemanticsNode().boundsInRoot)
            assertEquals(sliderBounds, slider().fetchSemanticsNode().boundsInRoot)
            compose.runOnIdle {
                val frame = FloatArray(2048) { -100f }
                held.value = held.value.copy(bins = frame, spectrumBins = frame)
            }
            repeat(4) { advanceReceiverTime(1000) }
            chip.assertDoesNotExist()
            assertEquals(bounds, graph().fetchSemanticsNode().boundsInRoot)
            assertEquals(sliderBounds, slider().fetchSemanticsNode().boundsInRoot)
            assertTrue(requests.isEmpty())
            assertEquals(0, commands)
        } finally {
            activity.pause().stop().destroy()
        }
    }

    @Test
    fun pickerSettingsSurviveLeavingCompositionAndReopening() {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            install(activity.get())
            open(true)
            exact("26998")
            compose.onNodeWithText("Snap on").performClick()
            compose.onNodeWithContentDescription("Increase by channel step").performClick()
            val original = marker()
            val shape = geometry()
            compose.runOnIdle { receiverVisible = false }
            compose.onNodeWithText("Identify").assertDoesNotExist()
            compose.runOnIdle { receiverVisible = true }
            assertEquals(original, marker())
            assertEquals(shape, geometry())
            compose.onNodeWithText("Snap off").assertExists()
            compose.onNodeWithText("Identify").performClick()
            compose.onNodeWithText("Identify").assertExists()
            assertEquals(original, marker())
            assertEquals(shape, geometry())
            compose.onNodeWithText("Snap off").assertExists()
            compose.onNodeWithText("Cancel").performClick()
            open(true)
            compose.onNodeWithText("26,998 Hz").assertIsDisplayed()
            compose.onNodeWithText("Snap off").assertExists()
            compose.onNodeWithText("Cancel").performClick()
            assertEquals(0, commands)
        } finally {
            activity.pause().stop().destroy()
        }
    }

    @Test
    fun resultStaysLowerOverTheSameTargetAndCloseReturnsToPicker() {
        var activity = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val owner = RadioService.signalId
        try {
            showObservationOnIdentify = true
            install(activity.get())
            open(true)
            exact("26998")
            compose.onNodeWithText("Snap on").performClick()
            compose.onNodeWithContentDescription("Increase by channel step").performClick()
            val position = marker()
            val shape = geometry()
            val bounds = graph().fetchSemanticsNode().boundsInRoot
            compose.onNodeWithText("Identify").performClick()
            val result = compose.onNodeWithTag("signal-id-result")
            val window = compose.onNodeWithTag("signal-id-result-window")
            fun assertLower() {
                val frame = result.fetchSemanticsNode().boundsInRoot
                val root = window.fetchSemanticsNode().boundsInRoot
                assertTrue(frame.center.y > root.center.y)
                assertEquals(root.bottom, frame.bottom, 1f)
            }
            result.assertIsDisplayed()
            assertLower()
            assertEquals(position, marker())
            assertEquals(bounds, graph().fetchSemanticsNode().boundsInRoot)
            window.performTouchInput { click(topCenter + Offset(0f, 10f)) }
            assertTrue(owner.state.value!!.working)
            assertEquals(position, marker())
            compose.runOnIdle {
                org.robolectric.shadows.ShadowDialog.getLatestDialog().onBackPressed()
            }
            result.assertDoesNotExist()
            assertNull(owner.state.value)
            assertEquals(position, marker())
            compose.onNodeWithText("Identify").performClick()
            val request = checkNotNull(owner.state.value)
            val card =
                SignalCard(
                    ProbePlan(rate, rf, request.target, rate, 26998),
                    0,
                    5L * rate,
                    5L * rate,
                    5L * rate,
                    0,
                    0,
                    0,
                    SignalFeatureMeter(0.0, 7500.0).finish(),
                    emptyList(),
                    false,
                )
            compose.runOnIdle {
                owner.state.value = request.copy(working = false, message = "", card = card)
            }
            assertLower()
            assertEquals(position, marker())
            compose.onNodeWithText("Identify again").performClick()
            result.assertDoesNotExist()
            assertEquals(position, marker())
            assertEquals(shape, geometry())
            compose.onNodeWithText("Identify").performClick()
            compose.runOnIdle {
                owner.state.value =
                    checkNotNull(owner.state.value).copy(working = false, message = "", card = card)
            }
            val saved = Bundle()
            activity.pause().saveInstanceState(saved).stop().destroy()
            RuntimeEnvironment.setQualifiers("w891dp-h411dp-land")
            activity =
                Robolectric.buildActivity(ComponentActivity::class.java)
                    .create(saved)
                    .start()
                    .restoreInstanceState(saved)
                    .postCreate(saved)
                    .resume()
                    .visible()
            install(activity.get())
            assertLower()
            assertEquals(position, marker())
            compose.onNodeWithText("Close").performClick()
            result.assertDoesNotExist()
            assertNull(owner.state.value)
            assertEquals(position, marker())
            assertEquals(shape, geometry())
            compose.onNodeWithText("Cancel").performClick()
            graph().assertDoesNotExist()
            assertEquals(0, commands)
        } finally {
            owner.dismiss()
            activity.pause().stop().destroy()
        }
    }

    @Test
    fun workingAndCompletedResultsRemainUntilExplicitClose() {
        var activity = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val owner = RadioService.signalId
        val request =
            IdentifyView(391L, rf - 21000, 41, 12, 7, "Listening", working = true, input = stamp)
        val card =
            SignalCard(
                ProbePlan(rate, rf, rf - 21000, rate, 26998),
                0,
                5L * rate,
                4L * rate,
                5L * rate,
                1,
                0,
                0,
                SignalFeatureMeter(0.0, 7500.0).finish(),
                emptyList(),
                false,
            )
        try {
            owner.state.value = request
            install(activity.get())
            compose.onNodeWithText("Listening").assertIsDisplayed()
            repeat(5) { i ->
                compose.runOnIdle {
                    RadioService.radio.channelCommandRevision.incrementAndGet()
                    held.value =
                        held.value.copy(samples = (i + 1L) * rate, waterfallVersion = i.toLong())
                    owner.state.value = request.copy(observedSamples = (i + 1L) * rate, gaps = i)
                }
                advanceReceiverTime(1000)
                compose.onNodeWithText("Cancel").assertIsDisplayed()
            }
            compose.runOnIdle {
                owner.state.value = request.copy(working = false, message = "", card = card)
            }
            repeat(32) { i ->
                compose.runOnIdle {
                    RadioService.radio.channelCommandRevision.incrementAndGet()
                    held.value =
                        held.value.copy(
                            samples = (i + 6L) * rate,
                            waterfallVersion = (i + 5).toLong(),
                            sourceId = if (i > 15) 42 else 41,
                            running = i < 25,
                        )
                }
                advanceReceiverTime(1000)
                compose.onNodeWithText("Close").assertIsDisplayed()
            }
            assertSame(card, owner.state.value?.card)
            val saved = Bundle()
            activity.pause().saveInstanceState(saved).stop().destroy()
            RuntimeEnvironment.setQualifiers("w891dp-h411dp-land")
            activity =
                Robolectric.buildActivity(ComponentActivity::class.java)
                    .create(saved)
                    .start()
                    .restoreInstanceState(saved)
                    .postCreate(saved)
                    .resume()
                    .visible()
            install(activity.get())
            compose.onNodeWithText("Close").assertIsDisplayed()
            assertSame(card, owner.state.value?.card)
            compose.onNodeWithText("Close").performClick()
            assertNull(owner.state.value)
        } finally {
            owner.dismiss()
            activity.pause().stop().destroy()
        }
    }

    private fun survive(menu: Boolean) {
        var activity = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            install(activity.get())
            open(menu)
            compose.onNodeWithText("Snap on").performClick()
            compose.onNodeWithContentDescription("Increase by channel step").performClick()
            exact("26998")
            graph().performTouchInput {
                down(0, center - Offset(width * .1f, 0f))
                down(1, center + Offset(width * .1f, 0f))
                for (i in 1..4) {
                    updatePointerTo(0, center - Offset(width * (.1f + i * .025f), 0f))
                    updatePointerTo(1, center + Offset(width * (.1f + i * .025f), 0f))
                    move()
                }
                up(1)
                up(0)
            }
            val position = marker()
            val selected = geometry()
            repeat(32) { i ->
                compose.runOnIdle {
                    val raw = FloatArray(2048) { -100f }
                    raw[1000 + (i % 2) * 10] = -38f
                    if (i == 8) {
                        advanceTargetGap(epoch, seek, true, "Source sample gap")
                        stamp = stamp.copy(epoch = epoch.get(), replaySeek = seek.get())
                    }
                    if (i == 17) stamp = stamp.copy(revision = stamp.revision + 1)
                    held.value =
                        held.value.copy(bins = raw, spectrumBins = raw, samples = (i + 1L) * rate)
                }
                advanceReceiverTime(1000)
            }
            compose.onNodeWithText("Identify").assertIsEnabled()
            assertTrue(requests.isEmpty())
            val saved = Bundle()
            activity.pause().saveInstanceState(saved).stop().destroy()
            RuntimeEnvironment.setQualifiers("w891dp-h411dp-land")
            activity =
                Robolectric.buildActivity(ComponentActivity::class.java)
                    .create(saved)
                    .start()
                    .restoreInstanceState(saved)
                    .postCreate(saved)
                    .resume()
                    .visible()
            install(activity.get())
            assertEquals(position, marker())
            assertEquals(selected, geometry())
            compose.onNodeWithText("Snap off").assertExists()
            slider().assertIsDisplayed()
            compose.onNodeWithText("26,998 Hz").assertIsDisplayed()
            assertTrue(requests.isEmpty())
            assertEquals(0, commands)
            compose.onNodeWithText("Identify").performClick()
            assertEquals(1, requests.size)
            assertEquals(26998, requests.single().third)
            assertEquals(8L, requests.single().first.epoch!!)
            assertEquals(0, commands)
        } finally {
            activity.pause().stop().destroy()
        }
    }

    @Test fun radioEntrySurvivesFramesGapAndRotation() = survive(true)

    @Test fun heldSpectrumEntrySurvivesFramesGapAndRotation() = survive(false)

    @Test
    fun readsAndRevalidatesSourceOnPress() {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            install(activity.get())
            open(true)
            fun invalidations() =
                RadioService.radio
                    .exportLog()
                    .lineSequence()
                    .filter { "Signal ID target:" in it }
                    .toList()
            val before = invalidations().size
            clickInput = stamp.copy(source = 99)
            compose.onNodeWithText("Identify").performClick()
            compose.onNodeWithText("IQ source changed.").assertExists()
            compose.onNodeWithText("Identify").assertIsNotEnabled()
            compose.runOnIdle {
                stamp = clickInput!!
                clickInput = null
            }
            compose.onNodeWithText("Select again").performClick()
            for ((state, message) in
                listOf(
                    TargetIq.STOPPED to "IQ reception stopped.",
                    TargetIq.DISCONNECTED to "IQ receiver disconnected.",
                    TargetIq.EOF to "IQ replay ended.",
                )) {
                compose.runOnIdle { stamp = stamp.copy(status = state) }
                compose.onNodeWithText(message).assertIsDisplayed()
                compose.onNodeWithText("Select again").assertIsNotEnabled()
                compose.onNodeWithText("Identify").assertIsNotEnabled()
                compose.runOnIdle { stamp = stamp.copy(status = TargetIq.READY) }
                compose.onNodeWithText("Identify").assertIsNotEnabled()
                compose.onNodeWithText("Select again").performClick()
            }
            compose.runOnIdle {
                advanceTargetGap(epoch, seek, true, "Replay seek to sample 120000")
                stamp = stamp.copy(replaySeek = seek.get(), epoch = epoch.get())
            }
            compose.onNodeWithText("IQ replay position changed.").assertIsDisplayed()
            compose.onNodeWithText("Select again").performClick()
            compose.runOnIdle { stamp = stamp.copy(center = rf + 6250, listening = rf + 6250) }
            compose.onNodeWithText("Receiver retuned.").assertIsDisplayed()
            compose.runOnIdle {
                org.robolectric.shadows.ShadowDialog.getLatestDialog().onBackPressed()
            }
            compose.onNodeWithText("Select again").assertDoesNotExist()
            val reported = invalidations().drop(before)
            assertEquals(6, reported.size)
            assertTrue(reported.first().contains("Old source=41"))
            assertTrue(reported.first().contains("New source=99"))
            assertTrue(
                reported.all {
                    "center=" in it && "rate=" in it && "epoch=" in it && "revision=" in it
                }
            )
            assertTrue(requests.isEmpty())
            assertEquals(0, commands)
        } finally {
            activity.pause().stop().destroy()
        }
    }

    @Test
    fun widthSliderAndExactInputDriveTheSamePassband() {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        fun position(v: Float) =
            slider().performSemanticsAction(SemanticsActions.SetProgress) { it(v) }
        try {
            install(activity.get())
            open(true)
            val originalMarker = marker()
            val originalZoom = geometry().substringBefore("×")
            position(0f)
            compose.onNodeWithText("2,500 Hz").assertExists()
            position(1f)
            compose.onNodeWithText("982,000 Hz").assertExists()
            position(.5f)
            compose.onNodeWithText("49,548 Hz").assertExists()
            slider().performTouchInput {
                down(centerLeft + Offset(width * .2f, 0f))
                moveTo(center, 120)
            }
            val during = slider().fetchSemanticsNode().config[SemanticsProperties.StateDescription]
            assertTrue(geometry().endsWith(during.replace(",", "").replace("Hz", "Hz wide")))
            slider().performTouchInput { up() }
            assertEquals(originalMarker, marker())
            assertEquals(originalZoom, geometry().substringBefore("×"))
            compose.onNodeWithText("Manual").assertExists()
            compose.onNodeWithText("Auto").performClick()
            compose.onNodeWithText("Fallback").assertExists()
            exact("26998")
            compose.onNodeWithText("26,998 Hz").assertIsDisplayed()
            exact("27000")
            compose.onNodeWithText("27,000 Hz").assertIsDisplayed()
            compose.onNodeWithText("Identify").performClick()
            assertEquals(Triple(stamp, rf - 21000, 27000), requests.single())
            assertEquals(0, commands)
        } finally {
            activity.pause().stop().destroy()
        }
    }

    @Test
    fun edgeLimitsAndMeasuredAutoAreVisibleOnThePicker() {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            held.value = held.value.copy(channelOffsetHz = rate / 2 - 1250)
            stamp = stamp.copy(listening = rf + rate / 2 - 1250)
            install(activity.get())
            open(true)
            compose.onNodeWithText("2,500 Hz").assertIsDisplayed()
            slider().assertIsNotEnabled()
            compose.onNodeWithContentDescription("Increase by channel step").performClick()
            compose.onNodeWithText("Identify").assertIsNotEnabled()
            compose.onNodeWithText("0 Hz").assertIsDisplayed()
            compose.onNodeWithContentDescription("Decrease by channel step").performClick()
            slider().assertIsEnabled()
            slider().performSemanticsAction(SemanticsActions.SetProgress) { it(1f) }
            compose.onNodeWithText("12,500 Hz").assertIsDisplayed()
            compose.onNodeWithText("Cancel").performClick()
            compose.runOnIdle {
                held.value = held.value.copy(channelOffsetHz = -21000)
                stamp = stamp.copy(listening = rf - 21000)
            }
            open(true)
            exact("26998")
            repeat(15) { i ->
                compose.runOnIdle {
                    val frame = FloatArray(2048) { -100f }
                    for (j in -4..4) frame[982 + j] = -35f - kotlin.math.abs(j) * 2.5f
                    held.value =
                        held.value.copy(
                            bins = frame,
                            spectrumBins = frame,
                            samples = (i + 1L) * rate / 10,
                        )
                }
                advanceReceiverTime(100)
            }
            compose.onNodeWithText("161.979000 MHz · -35 dBFS").performScrollTo().performClick()
            compose.onNodeWithText("26,998 Hz").assertIsDisplayed()
            compose.onNodeWithText("Auto").performClick()
            compose.onNodeWithText("−10 dB").assertExists()
            compose.onNodeWithText("4,000 Hz").assertIsDisplayed()
            assertTrue(requests.isEmpty())
            assertEquals(0, commands)
        } finally {
            activity.pause().stop().destroy()
        }
    }
}
