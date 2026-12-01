package dev.carpathian.sdr

import android.content.Context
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
import dev.carpathian.sdr.core.FrequencyProjection
import dev.carpathian.sdr.core.FrequencyViewport
import dev.carpathian.sdr.core.RadioConfig
import dev.carpathian.sdr.core.WaterfallHistory
import dev.carpathian.sdr.core.WavPlaybackState
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config

/** The 99–101 MHz picker must remain linear under either Radio display setting. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "w411dp-h891dp")
class SignalTargetProjectionRegressionTest {
    @get:Rule val compose = createEmptyComposeRule()

    private val rf = 100_000_000L
    private val rate = 2_000_000
    private val prior = FrequencyViewport(2f, .5f)
    private val contextOn = mutableStateOf(false)
    private var entry = rf
    private var showResult = false
    private val radioPrefs
        get() =
            RuntimeEnvironment.getApplication().getSharedPreferences("radio", Context.MODE_PRIVATE)

    private val requests = mutableListOf<Triple<SignalTargetInput, Long, Int>>()
    private val history = WaterfallHistory()
    private val state =
        mutableStateOf(
            RadioState(
                config = RadioConfig(rf, rate),
                sourceId = 41,
                running = true,
                samples = rate.toLong(),
            )
        )
    private var input by
        mutableStateOf(SignalTargetInput(41, rf, rate, rate, rf, 7, 12, 0, TargetIq.READY))
    private val host =
        object : SignalTargetHost {
            override val workspace = SignalTargetWorkspace()

            override fun targetInput(st: RadioState) = input

            override fun identifySelection(
                anchor: SignalTargetInput,
                hz: Long,
                width: Int,
            ): SignalTargetInput? {
                if (
                    anchor.invalidation(input) != null ||
                        input.status != TargetIq.READY ||
                        !input.fits(hz, width)
                )
                    return input
                requests += Triple(anchor, hz, width)
                if (showResult)
                    RadioService.signalId.state.value =
                        IdentifyView(
                            requests.size.toLong(),
                            hz,
                            input.source,
                            input.revision,
                            input.epoch,
                            "Listening",
                            working = true,
                            input = input,
                        )
                return null
            }
        }

    private fun configure(
        replay: Boolean,
        snap: Boolean = false,
        context: Boolean = false,
        selected: Long = rf,
        span: Int = rate,
    ) {
        RuntimeEnvironment.getApplication()
            .getSharedPreferences("signal-id", Context.MODE_PRIVATE)
            .edit()
            .putFloat("zoom", 2f)
            .putInt("manualWidth", 40_000)
            .putBoolean("snap", snap)
            .commit()
        state.value = state.value.copy(replay = replay)
        radioPrefs.edit().putBoolean(DisplayPreferences.FOCUS_CONTEXT_KEY, context).commit()
        contextOn.value = context
        entry = selected
        input = input.copy(span = span, listening = if (replay) selected else rf)
        if (replay) host.workspace.openRecording(input) else host.workspace.open(entry)
    }

    private fun install(activity: ComponentActivity) {
        activity.setContent {
            CompositionLocalProvider(LocalFocusContext provides contextOn.value) {
                MaterialTheme {
                    val st = state.value
                    SignalTargetDialog(
                        st,
                        entry,
                        prior,
                        st.displayLevels,
                        history,
                        6250,
                        {},
                        host = host,
                        result = { if (showResult) SignalIdDialog(st, {}, {}) },
                    )
                }
            }
        }
    }

    private fun graph() =
        compose.onNodeWithContentDescription("Spectrum and waterfall target", substring = true)

    private fun tap(x: Float, y: Float = .25f) {
        graph().performTouchInput { click(Offset(width * x, height * y)) }
    }

    private fun drag(from: Float, to: Float, y: Float = .25f) {
        graph().performTouchInput {
            down(Offset(width * from, height * y))
            moveTo(Offset(width * to, height * y), 120)
            up()
        }
    }

    private fun marker(hz: Long) {
        compose.onNodeWithText("%.6f MHz".format(java.util.Locale.US, hz / 1e6)).assertExists()
        assertEquals(hz, host.workspace.draft?.target?.selected)
    }

    private fun assertWidth(width: Int) {
        assertEquals(width, host.workspace.draft?.target?.width)
        compose.onNodeWithText("%,d Hz".format(java.util.Locale.US, width)).assertExists()
        assertTrue(
            graph()
                .fetchSemanticsNode()
                .config[SemanticsProperties.StateDescription]
                .endsWith("$width Hz wide")
        )
    }

    private fun assertBox(left: Double, marker: Double, right: Double) {
        val box = graph().fetchSemanticsNode().config[SignalTargetOverlayKey]
        assertEquals(left, box.leftEdge!!, .000005)
        assertEquals(marker, box.marker!!, .000005)
        assertEquals(right, box.rightEdge!!, .000005)
        assertEquals(left, box.shadeLeft, .000005)
        assertEquals(right, box.shadeRight, .000005)
    }

    private fun advance(millis: Long) {
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(millis, TimeUnit.MILLISECONDS)
        compose.mainClock.advanceTimeBy(millis)
    }

    private fun referenceSelection(replay: Boolean, context: Boolean) {
        configure(replay, context = context)
        showResult = true
        var activity = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val radio = RadioService.radio
        val before = radio.state.value
        val revision = radio.channelCommandRevision.get()
        val active = RadioService.selection.active.value
        val player = RadioService.player.state.value
        try {
            install(activity.get())
            graph().assertIsDisplayed()
            compose.onNodeWithText("Identify").assertIsEnabled()
            marker(rf)
            assertWidth(40_000)
            tap(.15f)
            marker(99_650_000L)
            assertBox(.13, .15, .17)
            drag(.17f, .13f)
            marker(99_648_000L)
            // Always 100.350 MHz, with a symmetric box, regardless of the Radio setting.
            tap(.85f, .25f) // spectrum
            marker(100_350_000L)
            assertBox(.83, .85, .87)
            tap(.85f, .75f) // waterfall
            marker(100_350_000L)
            assertBox(.83, .85, .87)
            drag(.83f, .87f)
            marker(100_352_000L)
            assertWidth(40_000)
            tap(.85f)
            marker(100_350_000L)
            val selected = host.workspace.draft?.target
            assertEquals(prior, selected?.view)
            compose.runOnIdle { contextOn.value = !context }
            marker(100_350_000L)
            assertBox(.83, .85, .87)
            assertEquals(selected, host.workspace.draft?.target)
            compose.runOnIdle { contextOn.value = context }
            // Display frames and normal sample progress are not receiver retunes.
            repeat(4) { frame ->
                compose.runOnIdle {
                    val bins = FloatArray(2000) { -100f }
                    bins[1250 + frame] = -35f
                    state.value =
                        state.value.copy(
                            bins = bins,
                            spectrumBins = bins,
                            samples = state.value.samples + rate,
                            waterfallVersion = frame.toLong() + 1,
                        )
                }
                advance(1000)
            }
            marker(100_350_000L)
            assertWidth(40_000)
            assertBox(.83, .85, .87)
            assertEquals(selected, host.workspace.draft?.target)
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
            marker(100_350_000L)
            assertWidth(40_000)
            assertBox(.83, .85, .87)
            assertEquals(selected, host.workspace.draft?.target)
            compose.onNodeWithText("Identify").performClick()
            assertEquals(Triple(input, 100_350_000L, 40_000), requests.single())
            val observation = RadioService.signalId.state.value
            compose.onNodeWithTag("signal-id-result").assertIsDisplayed()
            compose.runOnIdle {
                contextOn.value = !context
                state.value = state.value.copy(samples = state.value.samples + rate)
            }
            compose.onNodeWithTag("signal-id-result").assertIsDisplayed()
            assertSame(observation, RadioService.signalId.state.value)
            assertEquals(selected, host.workspace.draft?.target)
            compose.onNodeWithText("Receiver retuned.").assertDoesNotExist()
            assertSame(before, radio.state.value)
            assertEquals(revision, radio.channelCommandRevision.get())
            assertEquals(active, RadioService.selection.active.value)
            assertSame(player, RadioService.player.state.value)
            assertEquals(FrequencyViewport(2f, .5f), prior)
            assertEquals(context, DisplayPreferences.focusContext(radioPrefs))
        } finally {
            if (showResult) RadioService.signalId.dismiss()
            activity.pause().stop().destroy()
        }
    }

    @Test
    fun linearLiveWithRadioCompressionOff() = referenceSelection(replay = false, context = false)

    @Test
    fun linearReplayWithRadioCompressionOff() = referenceSelection(replay = true, context = false)

    @Test
    fun linearLiveWithRadioCompressionOn() = referenceSelection(replay = false, context = true)

    @Test
    fun linearReplayWithRadioCompressionOn() = referenceSelection(replay = true, context = true)

    @Test
    fun linearCaptureEdgeDoesNotEnlargeTheUsableSpan() {
        configure(replay = false, context = true, selected = 99_325_000, span = 1_800_000)
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            install(activity.get())
            val initial = requireNotNull(host.workspace.draft?.target)
            assertFalse(initial.projection().hasFlanks)
            assertEquals(99e6, initial.projection().visible.lowHz, 1e-6)
            assertEquals(100e6, initial.projection().visible.highHz, 1e-6)
            tap(.70f)
            marker(99_700_000L)
            assertBox(.68, .70, .72)
            tap(.70f, .75f)
            marker(99_700_000L)
            graph().performTouchInput {
                down(Offset(width * .68f, height * .75f))
                moveTo(Offset(width * .72f, height * .75f), 120)
                up()
            }
            marker(99_702_000L)
            assertWidth(40_000)
            tap(.01f)
            marker(99_100_000L) // captured RF beyond the usable span
            assertWidth(0)
            compose.onNodeWithText("Identify").assertIsNotEnabled()
            assertTrue(requests.isEmpty())
            tap(.70f)
            marker(99_700_000L)
            assertWidth(40_000)
            compose.onNodeWithText("Identify").assertIsEnabled().performClick()
            assertEquals(Triple(input, 99_700_000L, 40_000), requests.single())
        } finally {
            activity.pause().stop().destroy()
        }
    }

    private fun rawPeakSnap(context: Boolean) {
        configure(replay = false, snap = true, context = context, span = 1_800_000)
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val radio = RadioService.radio
        val revision = radio.channelCommandRevision.get()
        val before = radio.state.value
        fun cues() =
            radio.exportLog().lineSequence().count { "PointingHaptics vibrate cue=guidance" in it }
        try {
            install(activity.get())
            repeat(4) {
                compose.runOnIdle {
                    val averaged = FloatArray(2000) { -100f }
                    val raw = FloatArray(2000) { -100f }
                    for (dx in -4..4) {
                        averaged[700 + dx] = -48f - 3 * abs(dx)
                        averaged[1340 + dx] = -40f - 3 * abs(dx)
                        raw[1360 + dx] = -30f - 3 * abs(dx)
                        raw[300 + dx] = -29f - 3 * abs(dx)
                        raw[1700 + dx] = -25f - 3 * abs(dx)
                        raw[1950 + dx] = -10f - 3 * abs(dx) // outside usable span
                    }
                    state.value = state.value.copy(bins = raw, spectrumBins = averaged)
                }
                advance(400)
            }
            compose.onNodeWithText("100.360000 MHz · -30 dBFS").assertExists()
            compose.onNodeWithText("100.340000 MHz · -40 dBFS").assertExists()
            compose.onNodeWithText("99.700000 MHz · -48 dBFS").assertExists()
            compose.onNodeWithText("100.700000 MHz · -25 dBFS").assertDoesNotExist()
            compose.onNodeWithText("99.300000 MHz · -29 dBFS").assertDoesNotExist()
            compose.onNodeWithText("100.950000 MHz · -10 dBFS").assertDoesNotExist()
            val cueCount = cues()
            val visibleChip = compose.onNodeWithText("100.340000 MHz · -40 dBFS")
            visibleChip.performScrollTo()
            visibleChip.performSemanticsAction(SemanticsActions.OnClick)
            marker(100_340_000L)
            assertWidth(40_000)
            assertEquals(cueCount, cues())
            val p = requireNotNull(host.workspace.draft?.target).projection()
            tap(p.screenAt(100_356_000.0)!!.toFloat()) // four RF bins from the raw-only peak
            marker(100_360_000L)
            assertWidth(40_000)
            assertEquals(cueCount + 1, cues())
            graph().performTouchInput {
                down(0, center - Offset(width * .1f, 0f))
                down(1, center + Offset(width * .1f, 0f))
                updatePointerTo(0, center - Offset(width * .2f, 0f))
                updatePointerTo(1, center + Offset(width * .2f, 0f))
                move()
                up(1)
                up(0)
            }
            marker(100_360_000L)
            assertWidth(40_000)
            assertEquals(cueCount + 1, cues()) // no stray tap or snap on pinch release
            val zoomed = requireNotNull(host.workspace.draft?.target)
            assertEquals(4f, zoomed.view.zoom, .00001f)
            assertFalse(zoomed.projection().hasFlanks)
            assertBox(.46, .50, .54)
            compose.onNodeWithText("99.700000 MHz · -48 dBFS").assertDoesNotExist()
            compose.onNodeWithText("Snap on").performClick()
            tap(.75f, .25f)
            marker(100_485_000L)
            assertBox(.71, .75, .79)
            tap(.75f, .75f)
            marker(100_485_000L)
            assertBox(.71, .75, .79)
            assertTrue(requests.isEmpty())
            assertSame(before, radio.state.value)
            assertEquals(revision, radio.channelCommandRevision.get())
        } finally {
            activity.pause().stop().destroy()
        }
    }

    @Test fun rawPeakSnapWithRadioCompressionOff() = rawPeakSnap(context = false)

    @Test fun rawPeakSnapWithRadioCompressionOn() = rawPeakSnap(context = true)

    private fun radioViewportSurvivesPicker(context: Boolean) {
        configure(replay = false, context = context)
        host.workspace.close()
        state.value = state.value.copy(channelOffsetHz = 200_000)
        input = input.copy(listening = rf + 200_000)
        val radioView = FrequencyViewport(3f, .6f)
        var observedProjection: FrequencyProjection? = null
        var commands = 0
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val radio = RadioService.radio
        val before = radio.state.value
        val revision = radio.channelCommandRevision.get()
        try {
            activity.get().setContent {
                CompositionLocalProvider(
                    LocalFocusContext provides contextOn.value,
                    LocalSignalTargetHost provides host,
                ) {
                    MaterialTheme {
                        val st = state.value
                        val p = rememberReceiverProjection(st, radioView, LocalFocusContext.current)
                        SideEffect { observedProjection = p }
                        ReceiverScreen(
                            state = st,
                            source = "Live test",
                            frequencyHz = st.config.frequencyHz + st.channelOffsetHz,
                            starting = false,
                            busy = false,
                            viewport = radioView,
                            levels = st.displayLevels,
                            smoothing = true,
                            history = history,
                            fine = false,
                            onFineChange = { commands++ },
                            onGestureStart = { commands++ },
                            onGraphAction = { _, _ -> commands++ },
                            onFrequency = { commands++ },
                            onStep = { commands++ },
                            onTransform = { _, _ -> commands++ },
                            onTune = { commands++ },
                            onStart = { commands++ },
                            onStop = { commands++ },
                            onCancelStart = { commands++ },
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
            compose.onNodeWithContentDescription("Receiver menu").assertIsDisplayed()
            val mainBefore = requireNotNull(observedProjection)
            assertEquals(context, mainBefore.hasFlanks)
            assertEquals(3.0, mainBefore.zoom, 0.0)
            compose.onNodeWithContentDescription("Receiver menu").performClick()
            compose.onNodeWithText("Identify signal").performClick()
            graph().assertIsDisplayed()
            val pickerBefore = requireNotNull(host.workspace.draft?.target)
            assertFalse(pickerBefore.projection().hasFlanks)
            assertEquals(2f, pickerBefore.view.zoom)
            graph().performTouchInput {
                down(0, center - Offset(width * .1f, 0f))
                down(1, center + Offset(width * .1f, 0f))
                updatePointerTo(0, center - Offset(width * .2f, 0f))
                updatePointerTo(1, center + Offset(width * .2f, 0f))
                move()
                up(1)
                up(0)
            }
            graph().assertExists()
            val zoomed = requireNotNull(host.workspace.draft?.target)
            assertEquals(4f, zoomed.view.zoom, .00001f)
            assertFalse(zoomed.projection().hasFlanks)
            tap(.7f, .75f)
            graph().assertExists()
            assertNotEquals(pickerBefore.selected, host.workspace.draft?.target?.selected)
            compose.onNodeWithText("Cancel").performClick()
            graph().assertDoesNotExist()
            compose.onNodeWithContentDescription("Receiver menu").assertIsDisplayed()
            assertNull(host.workspace.entry.value)
            val waterfall = compose.onNodeWithTag("receiver-waterfall").getUnclippedBoundsInRoot()
            val lock =
                compose
                    .onNodeWithContentDescription("Lock radio controls")
                    .getUnclippedBoundsInRoot()
            assertEquals(6f, (waterfall.right - lock.right).value, 1f)
            assertEquals(6f, (waterfall.bottom - lock.bottom).value, 1f)
            assertSame(mainBefore, observedProjection)
            assertEquals(3.0, observedProjection!!.zoom, 0.0)
            assertEquals(FrequencyViewport(3f, .6f), radioView)
            assertEquals(context, contextOn.value)
            assertEquals(context, DisplayPreferences.focusContext(radioPrefs))
            assertEquals(0, commands)
            assertTrue(requests.isEmpty())
            assertSame(before, radio.state.value)
            assertEquals(revision, radio.channelCommandRevision.get())
        } finally {
            activity.pause().stop().destroy()
        }
    }

    @Test
    fun radioViewportAndSettingSurviveCancelWhenCompressionOff() =
        radioViewportSurvivesPicker(context = false)

    @Test
    fun radioViewportAndSettingSurviveCancelWhenCompressionOn() =
        radioViewportSurvivesPicker(context = true)

    @Test
    @Config(sdk = [33], qualifiers = "w891dp-h411dp-land")
    fun landscapeRadioRestoresItsViewportAndBottomRightLockAfterIdentify() =
        radioViewportSurvivesPicker(context = true)
}
