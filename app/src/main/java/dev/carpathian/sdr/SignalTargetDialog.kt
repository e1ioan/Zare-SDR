package dev.carpathian.sdr

import android.content.Context
import android.os.SystemClock
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.*
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.carpathian.sdr.core.*
import dev.carpathian.sdr.core.signalid.*
import java.util.Locale
import kotlin.math.*
import kotlinx.coroutines.delay

private fun freq(hz: Long) = "%.6f MHz".format(Locale.US, hz / 1e6)

@Composable
private fun Nudge(label: String, description: String, step: () -> Unit) {
    val action by rememberUpdatedState(step)
    Button(
        onClick = step,
        modifier =
            Modifier.semantics { contentDescription = description }
                .pointerInput(Unit) {
                    awaitEachGesture {
                        val down =
                            awaitFirstDown(
                                requireUnconsumed = false,
                                pass = PointerEventPass.Initial,
                            )
                        var held = false
                        val up =
                            withTimeoutOrNull(400L) {
                                waitForUpOrCancellation(PointerEventPass.Initial)
                            }
                        if (up == null && currentEvent.changes.any { it.pressed }) {
                            held = true
                            down.consume()
                            while (currentEvent.changes.any { it.pressed }) {
                                action()
                                val released =
                                    withTimeoutOrNull(100L) {
                                        waitForUpOrCancellation(PointerEventPass.Initial)
                                    }
                                if (released != null) {
                                    released.consume()
                                    break
                                }
                            }
                        }
                        if (held) currentEvent.changes.forEach { it.consume() }
                    }
                },
    ) {
        Text(label)
    }
}

internal val LocalSignalTargetHost =
    staticCompositionLocalOf<SignalTargetHost> { RadioService.signalId }

/** The actual normalized geometry drawn by the single overlay spanning both graphs. */
internal val SignalTargetOverlayKey = SemanticsPropertyKey<TargetOverlay>("SignalTargetOverlay")

@Composable
private fun TargetWidthControl(
    target: SignalTarget,
    enabled: Boolean,
    change: (SignalTarget) -> Unit,
    editing: Boolean,
    edit: (Boolean) -> Unit,
) {
    val value = "%,d Hz".format(Locale.US, target.width)
    val limit = target.maximumWidthAt(target.selected)
    val mode =
        when {
            target.manual -> "Manual"
            target.measured != null -> "−10 dB"
            target.width == minOf(TargetWidths.fallback(target.selected, target.span), limit) ->
                "Fallback"
            else -> "Held width"
        }
    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Selection width", style = MaterialTheme.typography.labelLarge)
                Text(mode, style = MaterialTheme.typography.labelSmall)
            }
            TextButton(
                onClick = { edit(!editing) },
                enabled = enabled && limit >= TargetWidths.MIN,
            ) {
                Text(value)
            }
            TextButton(
                onClick = {
                    change(target.setWidth(null))
                    edit(false)
                },
                enabled = enabled && limit >= TargetWidths.MIN,
            ) {
                Text("Auto")
            }
        }
        if (editing) {
            var raw by rememberSaveable { mutableStateOf(target.width.toString()) }
            val hz = raw.toIntOrNull()?.takeIf { it in TargetWidths.MIN..limit }
            fun applyWidth() {
                hz?.let {
                    change(target.setWidth(it))
                    edit(false)
                }
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = raw,
                    onValueChange = { raw = it },
                    modifier = Modifier.weight(1f),
                    label = { Text("Full width (Hz)") },
                    singleLine = true,
                    keyboardOptions =
                        KeyboardOptions(
                            keyboardType = KeyboardType.Number,
                            imeAction = ImeAction.Done,
                        ),
                    keyboardActions = KeyboardActions(onDone = { applyWidth() }),
                )
                TextButton(onClick = ::applyWidth, enabled = hz != null) { Text("Apply") }
                TextButton(onClick = { edit(false) }) { Text("Cancel edit") }
            }
            Text(
                "Allowed %,d–%,d Hz".format(Locale.US, TargetWidths.MIN, limit),
                style = MaterialTheme.typography.labelSmall,
            )
        }
        Slider(
            value = target.sliderPosition,
            onValueChange = { change(target.slide(it)) },
            enabled = enabled && limit > TargetWidths.MIN,
            modifier =
                Modifier.fillMaxWidth().semantics {
                    contentDescription = "Selection width"
                    stateDescription = value
                },
        )
    }
}

/** Target state has a private viewport and no radio command callbacks. */
@Composable
internal fun SignalTargetDialog(
    st: RadioState,
    entry: Long,
    prior: FrequencyViewport,
    levels: DisplayLevels,
    history: WaterfallHistory,
    step: Long,
    cancel: () -> Unit,
    host: SignalTargetHost = LocalSignalTargetHost.current,
    result: @Composable () -> Unit = {},
) {
    val live = host.targetInput(st)
    val context = LocalContext.current
    val prefs =
        remember(context) {
            context.applicationContext.getSharedPreferences("signal-id", Context.MODE_PRIVATE)
        }
    val saved =
        remember(entry) { host.workspace.draft.takeIf { host.workspace.entry.value == entry } }
    val savedWidth =
        remember(entry) {
            prefs.getInt("manualWidth", 0).takeIf { it in TargetWidths.MIN..TargetWidths.MAX }
        }
    val savedZoom =
        remember(entry) {
            prefs
                .getFloat("zoom", prior.zoom.coerceAtLeast(4f))
                .takeIf { it.isFinite() }
                ?.coerceIn(1f, 16f) ?: 4f
        }
    var anchor by
        rememberSaveable(entry) {
            mutableStateOf(saved?.anchor ?: host.workspace.recordingAnchor ?: live)
        }
    var invalid by rememberSaveable(entry) { mutableStateOf(saved?.invalid) }
    var retry by rememberSaveable(entry) { mutableStateOf<String?>(null) }
    val warning = anchor.invalidation(live) ?: invalid
    val origin = anchor.center
    val rate = anchor.rate
    val span = anchor.span
    val start =
        remember(entry, origin, rate, span) {
            SignalTarget.start(origin, rate, span, entry, prior)
                .zoom(savedZoom)
                .setWidth(savedWidth)
        }
    val initial = saved?.target ?: start
    var hz by rememberSaveable(entry) { mutableLongStateOf(initial.selected) }
    var width by rememberSaveable(entry) { mutableIntStateOf(initial.width) }
    var zoom by rememberSaveable(entry) { mutableFloatStateOf(initial.view.zoom) }
    var center by rememberSaveable(entry) { mutableFloatStateOf(initial.view.center) }
    var manualWidth by rememberSaveable(entry) { mutableStateOf(initial.manualWidth) }
    var snap by
        rememberSaveable(entry) {
            mutableStateOf(saved?.target?.snapOn ?: prefs.getBoolean("snap", true))
        }
    var measured by rememberSaveable(entry) { mutableStateOf(initial.measured) }
    val target =
        start.copy(
            selected = hz,
            width = width,
            view = FrequencyViewport(zoom, center),
            manualWidth = manualWidth,
            snapOn = snap,
            measured = measured,
        )
    val latest by rememberUpdatedState(target)
    // The Radio screen's focus/context option does not apply to the private target picker.
    val displayViewport = target.displayViewport()
    val projection =
        remember(origin, rate, displayViewport) {
            FrequencyProjection.linear(origin, rate, displayViewport)
        }
    val currentProjection by rememberUpdatedState(projection)
    val overlay = remember(hz, width, projection) { target.overlay(projection) }
    SideEffect {
        if (host.workspace.entry.value == entry)
            host.workspace.draft = SignalTargetDraft(anchor, target, invalid)
    }
    fun saveSettings(t: SignalTarget) {
        prefs
            .edit()
            .putInt("manualWidth", t.manualWidth ?: 0)
            .putBoolean("snap", t.snapOn)
            .putFloat("zoom", t.view.zoom)
            .apply()
    }
    LaunchedEffect(manualWidth, snap, zoom) {
        delay(250)
        saveSettings(latest)
    }
    DisposableEffect(prefs) { onDispose { saveSettings(latest) } }
    fun set(t: SignalTarget) {
        hz = t.selected
        width = t.width
        zoom = t.view.zoom
        center = t.view.center
        manualWidth = t.manualWidth
        measured = t.measured
    }
    fun checkInput(now: SignalTargetInput) {
        if (invalid != null) return
        val why = anchor.invalidation(now)
        if (why != null) {
            invalid = why
            RadioService.radio.log(
                "Signal ID target: $why Old ${anchor.diagnostic()} New ${now.diagnostic()}"
            )
        } else {
            if (anchor.epoch != now.epoch) measured = null
            anchor = now
        }
    }
    LaunchedEffect(live) { checkInput(live) }

    fun selectAgain() {
        val now = host.targetInput(RadioService.radio.state.value)
        if (now.status != TargetIq.READY) return
        anchor = now
        invalid = null
        retry = null
        val marker =
            hz.takeIf { kotlin.math.abs(it - now.center) <= now.span / 2L } ?: now.listening
        set(
            SignalTarget.start(now.center, now.rate, now.span, marker, prior)
                .zoom(zoom)
                .setWidth(manualWidth)
        )
    }
    val manualScale = if (levels === st.displayLevels) null else levels.floorDb to levels.rangeDb
    val gain = st.config.gainIndex
    val peaks =
        remember(
            origin,
            rate,
            span,
            live.source,
            live.epoch,
            live.replaySeek,
            warning,
            gain,
            st.programmedControls,
            st.bins.size,
            manualScale,
            levels.rangeDb,
        ) {
            TargetSpectrum(origin, rate, span)
        }
    var chips by remember(peaks) { mutableStateOf(emptyList<TargetPeak>()) }
    // Calibration invalidation must wait for a new FFT frame before repopulating the cache.
    LaunchedEffect(st.bins) {
        if (warning == null && live.status == TargetIq.READY)
            peaks.update(st.spectrumBins, st.bins, SystemClock.elapsedRealtime())
    }
    LaunchedEffect(peaks) {
        while (true) {
            chips = peaks.chips(SystemClock.elapsedRealtime(), currentProjection)
            delay(1000)
        }
    }
    val haptics = remember(context) { AndroidPointingHaptics(context) }
    var edit by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(warning) { if (warning != null) edit = false }
    val palette = LocalGraphColors.current.waterfall
    val mono = LocalReceiverAppearance.current.black
    val accent = MaterialTheme.colorScheme.primary
    val fits = live.fits(hz, width)
    val canIdentify = warning == null && live.status == TargetIq.READY && fits
    Dialog(
        onDismissRequest = cancel,
        properties =
            DialogProperties(usePlatformDefaultWidth = false, dismissOnClickOutside = false),
    ) {
        BackHandler(enabled = edit) { edit = false }
        Surface(Modifier.fillMaxSize()) {
            BoxWithConstraints(Modifier.fillMaxSize().safeDrawingPadding().padding(8.dp)) {
                val landscape = maxWidth > maxHeight
                val controlHeight = maxHeight * .48f
                val controls: @Composable () -> Unit = {
                    Column(
                        Modifier.verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
                            Column(
                                Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                Text(
                                    "Identify signal",
                                    style = MaterialTheme.typography.titleMedium,
                                )
                                Text(freq(hz), style = MaterialTheme.typography.titleLarge)
                            }
                            SignalCatalogMenu(rememberSignalCatalogAccess())
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Nudge("◀", "Decrease by channel step") { set(latest.nudge(-step)) }
                            TextButton(onClick = { snap = !snap }) {
                                Text(if (snap) "Snap on" else "Snap off")
                            }
                            Nudge("▶", "Increase by channel step") { set(latest.nudge(step)) }
                        }
                        if (!target.manual && measured != null && measured != width)
                            Text("Measured %,d Hz · selection limited".format(Locale.US, measured))
                        if (st.replay)
                            Text(
                                "Replay %.2f s"
                                    .format(Locale.US, st.samples.toDouble() / st.config.sampleRate)
                            )
                        val message =
                            live.status.message
                                ?: (if (!fits) "The minimum selection width does not fit here."
                                else retry)
                        if (message != null) Text(message)
                        Row(
                            Modifier.fillMaxWidth()
                                .height(48.dp * maxOf(1f, LocalDensity.current.fontScale))
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            // The peak cache refreshes at 1 Hz, but the current viewport
                            // must hide out-of-view chips immediately after a zoom or pan.
                            chips
                                .filter { projection.screenAt(it.apex.toDouble()) != null }
                                .forEach { p ->
                                    AssistChip(
                                        onClick = { set(latest.withPeak(p)) },
                                        label = {
                                            Text(
                                                freq(p.apex) +
                                                    " · %.0f dBFS".format(Locale.US, p.db),
                                                maxLines = 1,
                                                softWrap = false,
                                            )
                                        },
                                    )
                                }
                        }
                    }
                }
                val widthControl: @Composable () -> Unit = {
                    TargetWidthControl(target, warning == null, ::set, edit && warning == null) {
                        edit = it
                    }
                }
                val plots: @Composable (Modifier) -> Unit = { modifier ->
                    if (warning != null) {
                        Column(
                            modifier.padding(12.dp).verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.Center,
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Text(warning)
                            val availability = live.status.message
                            if (availability != null && availability != warning) Text(availability)
                            OutlinedButton(
                                onClick = { selectAgain() },
                                enabled = live.status == TargetIq.READY,
                            ) {
                                Text("Select again")
                            }
                        }
                    } else
                        Box(modifier.clipToBounds()) {
                            Column(Modifier.fillMaxSize()) {
                                Spectrum(
                                    st,
                                    levels,
                                    displayViewport,
                                    true,
                                    Modifier.fillMaxWidth().weight(1f),
                                    { _, _ -> },
                                    {},
                                    emptyList(),
                                    step,
                                    {},
                                    { _, _ -> },
                                    {},
                                    targeting = true,
                                    projection = projection,
                                )
                                AndroidView(
                                    factory = { WaterfallView(it) },
                                    update = {
                                        it.update(
                                            history,
                                            levels.floorDb,
                                            st.waterfallVersion,
                                            displayViewport,
                                            .5f + st.channelOffsetHz.toFloat() / rate,
                                            true,
                                            levels.rangeDb,
                                            0,
                                            0,
                                            rate,
                                            palette,
                                            mono,
                                            targeting = true,
                                            centerHz = origin,
                                            projection = projection,
                                        )
                                    },
                                    modifier = Modifier.fillMaxWidth().weight(1f),
                                )
                            }
                            Canvas(
                                Modifier.fillMaxSize()
                                    .semantics {
                                        contentDescription =
                                            "Spectrum and waterfall target " + freq(hz)
                                        stateDescription =
                                            "%.1f× zoom, %d Hz wide".format(Locale.US, zoom, width)
                                        overlay?.let { this[SignalTargetOverlayKey] = it }
                                    }
                                    .pointerInput(peaks) {
                                        awaitEachGesture {
                                            val down = awaitFirstDown(requireUnconsumed = false)
                                            val downProjection = currentProjection
                                            var gesture = latest
                                            var moved = false
                                            var pinched = false
                                            var dragHz = gesture.selected.toDouble()
                                            do {
                                                val e = awaitPointerEvent()
                                                if (e.changes.count { it.pressed } > 1) {
                                                    pinched = true
                                                    val z = e.calculateZoom()
                                                    if (z.isFinite() && z > 0) {
                                                        gesture =
                                                            gesture.zoom(gesture.view.zoom * z)
                                                        set(gesture)
                                                    }
                                                } else if (!pinched) {
                                                    val pointer = e.changes.first()
                                                    val dx = pointer.positionChange().x
                                                    if (dx != 0f) {
                                                        moved = true
                                                        // Both positions use the same displayed
                                                        // linear frame.
                                                        val pixels =
                                                            size.width.toDouble().coerceAtLeast(1.0)
                                                        dragHz +=
                                                            targetFineDragHz(
                                                                currentProjection,
                                                                pointer.previousPosition.x / pixels,
                                                                pointer.position.x / pixels,
                                                            )
                                                        gesture =
                                                            gesture.place(dragHz.roundToLong())
                                                        set(gesture)
                                                        if (abs(dragHz - gesture.selected) > 1)
                                                            dragHz = gesture.selected.toDouble()
                                                    }
                                                }
                                                e.changes.forEach { it.consume() }
                                            } while (e.changes.any { it.pressed })
                                            if (!pinched) {
                                                val t =
                                                    gesture.place(
                                                        if (moved) dragHz.roundToLong()
                                                        else
                                                            downProjection
                                                                .frequencyAtPixel(
                                                                    down.position.x.toDouble(),
                                                                    size.width
                                                                        .toDouble()
                                                                        .coerceAtLeast(1.0),
                                                                )
                                                                .roundToLong()
                                                    )
                                                val p =
                                                    if (gesture.snapOn)
                                                        peaks.snap(
                                                            t.selected,
                                                            SystemClock.elapsedRealtime(),
                                                            t.projection(),
                                                        )
                                                    else null
                                                set(if (p != null) t.withPeak(p) else t)
                                                if (p != null) haptics.pulse(false)
                                            }
                                        }
                                    }
                            ) {
                                overlay?.let { box ->
                                    fun x(fraction: Double) = (fraction * size.width).toFloat()
                                    val left = x(box.shadeLeft)
                                    val right = x(box.shadeRight)
                                    drawRect(
                                        accent.copy(alpha = .20f),
                                        Offset(left, 0f),
                                        Size(right - left, size.height),
                                    )
                                    for (at in
                                        listOfNotNull(box.leftEdge, box.marker, box.rightEdge)
                                            .distinct()) drawLine(
                                        accent,
                                        Offset(x(at), 0f),
                                        Offset(x(at), size.height),
                                        if (at == box.marker) 2.dp.toPx() else 1.dp.toPx(),
                                    )
                                }
                            }
                        }
                }
                Column(Modifier.fillMaxSize()) {
                    if (landscape)
                        Row(Modifier.weight(1f)) {
                            plots(Modifier.weight(1f).fillMaxHeight())
                            Column(Modifier.weight(.72f)) {
                                Box(Modifier.weight(1f)) { if (warning == null) controls() }
                                widthControl()
                            }
                        }
                    else {
                        plots(Modifier.fillMaxWidth().weight(1f))
                        Box(Modifier.heightIn(max = controlHeight * .63f)) {
                            if (warning == null) controls()
                        }
                        widthControl()
                    }
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedButton(
                            onClick = cancel,
                            modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                        ) {
                            Text("Cancel")
                        }
                        Button(
                            onClick = {
                                val changed = host.identifySelection(anchor, hz, width)
                                if (changed != null) {
                                    checkInput(changed)
                                    retry =
                                        changed.status.message
                                            ?: "IQ changed before observation. Press Identify again."
                                }
                            },
                            enabled = canIdentify,
                            modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                        ) {
                            Text("Identify")
                        }
                    }
                }
            }
        }
        result()
    }
}
