package dev.carpathian.sdr

import android.graphics.drawable.ColorDrawable
import android.os.Build
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitHorizontalTouchSlopOrCancellation
import androidx.compose.foundation.gestures.horizontalDrag
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import dev.carpathian.sdr.core.*
import dev.carpathian.sdr.core.signalid.*
import java.util.Locale
import kotlin.math.*
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

private fun fmt(x: Double, digits: Int = 1) =
    java.lang.String.format(Locale.US, "%." + digits + "f", x)

private fun mhz(hz: Long) = fmt(hz / 1e6, 6).trimEnd('0').trimEnd('.') + " MHz"

private fun Strength.label() = if (this == Strength.CONFIRMED) "Confirmed" else "Sync found"

@Composable
internal fun SignalIdDialog(
    receiver: RadioState,
    onPanel: (String) -> Unit,
    onSelect: (Long) -> Unit,
) {
    val owner = RadioService.signalId
    val view by owner.state.collectAsState()
    val v = view ?: return
    if (v.spectrumWidth != null) {
        LiveSpectrogramDialog(v, owner)
        return
    }
    val c = v.card
    val catalog = rememberSignalCatalogAccess()
    var maximized by rememberSaveable(v.token) { mutableStateOf(false) }
    var expanded by
        rememberSaveable(v.token, c == null) {
            mutableStateOf(c != null && (maximized || c.proofs.isEmpty()))
        }
    var open by rememberSaveable(v.token) { mutableStateOf<String?>(null) }
    var note by rememberSaveable(v.token) { mutableStateOf<String?>(null) }
    var analysisStart by rememberSaveable(v.token) { mutableDoubleStateOf(Double.NaN) }
    var analysisEnd by rememberSaveable(v.token) { mutableDoubleStateOf(Double.NaN) }
    var linearEnvelope by rememberSaveable(v.token) { mutableStateOf(false) }
    var robustEnvelope by rememberSaveable(v.token) { mutableStateOf(true) }
    var manualSpectrogram by rememberSaveable(v.token) { mutableStateOf<SpectrogramView?>(null) }
    var fullOverview by rememberSaveable(v.token) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    var activationJob by remember(v.token) { mutableStateOf<Job?>(null) }
    DisposableEffect(v.token) { onDispose { activationJob?.cancel() } }
    val requested = c?.proofs?.firstOrNull { it.name == open }
    if (requested != null) {
        val action = signalIdDecoderChange(v, requested, receiver)
        val activating = activationJob != null
        fun cancelActivation() {
            activationJob?.cancel()
            activationJob = null
            open = null
        }
        LowerSignalIdDialog(
            onDismissRequest = ::cancelActivation,
            title = { Text("Open decoder") },
            text = {
                if (activating) Text("Waiting for the receiver to reach the decoder's channel…")
                else Text(action.reason ?: action.description)
            },
            confirmButton = {
                if (action.reason == null || activating)
                    TextButton(
                        enabled = !activating,
                        onClick = {
                            if (activationJob == null) {
                                activationJob =
                                    scope.launch(start = CoroutineStart.LAZY) {
                                        val why = activateSignalIdDecoder(v, requested, action)
                                        activationJob = null
                                        open = null
                                        if (why == null) {
                                            owner.dismiss()
                                            onPanel(requested.decoder)
                                        } else {
                                            note = why
                                        }
                                    }
                                activationJob?.start()
                            }
                        },
                    ) {
                        Text("Open decoder")
                    }
            },
            dismissButton = {
                TextButton(onClick = ::cancelActivation) {
                    Text(if (activating) "Cancel" else "Back")
                }
            },
        )
        return
    }
    LowerSignalIdDialog(
        onDismissRequest = { if (maximized) maximized = false else owner.dismiss() },
        maximized = maximized,
        onMaximize = {
            maximized = !maximized
            if (maximized && c?.features?.power != null) expanded = true
        },
        title = { Text(mhz(v.target) + " · Signal ID") },
        headerActions = { if (c != null) SignalCatalogMenu(catalog, result = true) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (v.working) {
                    val rate = v.input?.rate ?: 0
                    if (rate > 0) {
                        val seconds = v.observedSamples.toDouble() / rate
                        LinearProgressIndicator(
                            progress = { (seconds / 5).toFloat().coerceIn(0f, 1f) },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Text(fmt(seconds, 1) + " s of usable IQ · up to 5 s")
                    } else LinearProgressIndicator(Modifier.fillMaxWidth())
                    if (v.gaps > 0) Text("IQ gaps: ${v.gaps} · continuing observation")
                }
                if (v.message.isNotEmpty()) Text(v.message)
                if (c != null) {
                    owner.activationReason(v)?.let { Text("Saved observation · $it") }
                    note?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                    val f = c.features
                    val showChannelFeatures =
                        c.proofs.none {
                            it.decoder in setOf("RDS", "ADSB", "DMR", "M17", "YSF", "DSTAR")
                        }
                    if (c.proofs.isEmpty())
                        Text(if (f.count == 0) "Insufficient evidence" else "Unknown protocol")
                    for (proof in c.proofs) {
                        Text(
                            proof.strength.label() + " · " + proof.name,
                            style = MaterialTheme.typography.titleMedium,
                        )
                        Text(proof.count.toString() + " observations · " + proof.check)
                        if (proof.decoder !in decoderOrder) Text("Not supported by Zare")
                        else {
                            val blocked = signalIdDecoderChange(v, proof, receiver).reason
                            TextButton(enabled = blocked == null, onClick = { open = proof.name }) {
                                Text(
                                    (if (proof.decoder == "ISM") "Open ISM decoder · "
                                    else "Open decoder · ") + proof.name
                                )
                            }
                            if (blocked != null) Text(blocked)
                        }
                    }
                    Text("Selected width %.1f kHz".format(Locale.US, c.plan.selectedWidth / 1000.0))
                    if (c.proofs.isEmpty())
                        Text("Widen the selection to test signals that need a larger passband.")
                    if (c.proofs.isEmpty()) Text(f.family.replaceFirstChar { it.uppercase() })
                    Text(
                        fmt(c.measured.toDouble() / c.plan.rate, 2) +
                            " s observed" +
                            (if (
                                c.proofs.isEmpty() &&
                                    f.count > 0 &&
                                    f.family != "steady carrier" &&
                                    !f.family.startsWith("continuous")
                            )
                                " · " + f.count + " bursts"
                            else "")
                    )
                    if (c.totalObserved != c.measured)
                        Text(
                            fmt(c.totalObserved.toDouble() / c.plan.rate, 2) +
                                " s across all segments. Plots cover the final contiguous segment. Confirmed frames are retained across gaps."
                        )
                    if (c.short) Text("Short observation")
                    if (c.gaps > 0 || c.drops > 0)
                        Text("IQ gaps · " + c.gaps + " resets · " + c.drops + " skipped blocks")
                    if (c.clipped > 0) Text(c.clipped.toString() + " samples at the ADC rails")
                    if (showChannelFeatures) {
                        if (f.widthMs != null)
                            Text("Median burst width " + fmt(f.widthMs!!) + " ms")
                        if (f.spacingMs != null)
                            Text(
                                (if (f.repeating) "Repeats every " else "Observed interval ") +
                                    fmt(f.spacingMs!!) +
                                    " ms" +
                                    (f.spreadMs?.let { " · median deviation " + fmt(it) + " ms" }
                                        ?: "")
                            )
                        if (f.lowHz != null && f.highHz != null)
                            Text(
                                "Levels " +
                                    fmt(f.lowHz!! / 1000) +
                                    " and " +
                                    fmt(f.highHz!! / 1000) +
                                    " kHz · separation " +
                                    fmt((f.highHz!! - f.lowHz!!) / 1000) +
                                    " kHz"
                            )
                        if (f.lowHz != null && f.highHz != null)
                            Text(
                                "Level midpoint " +
                                    fmt((f.lowHz!! + f.highHz!!) / 2000) +
                                    " kHz relative to the selected frequency"
                            )
                        f.baud?.let { Text("Estimated symbol rate " + fmt(it, 0) + " baud") }
                        f.occupiedHz?.let {
                            Text("99% occupied bandwidth " + fmt(it / 1000) + " kHz")
                        }
                    }
                    SignalCatalogCandidates(catalog.state.catalog, c)
                    if (f.power != null)
                        TextButton(onClick = { expanded = !expanded }) {
                            Text(if (expanded) "Hide signal analysis" else "Signal analysis")
                        }
                    if (expanded) {
                        SignalAnalysis(
                            f,
                            v.target,
                            analysisStart,
                            analysisEnd,
                            linearEnvelope,
                            { linearEnvelope = it },
                            robustEnvelope,
                            { robustEnvelope = it },
                            manualSpectrogram,
                            { manualSpectrogram = it },
                            fullOverview,
                            { fullOverview = it },
                            maximized,
                        ) {
                            analysisStart = it.startMs
                            analysisEnd = it.endMs
                        }
                    }
                    val hint =
                        when (v.target) {
                            1090000000L -> "1090 MHz Mode S / ADS-B channel"
                            161975000L -> "AIS channel A"
                            162025000L -> "AIS channel B"
                            162000000L ->
                                "Midpoint between AIS A and B. Select 161.975 or 162.025 MHz to inspect a channel."
                            else -> null
                        }
                    if (hint != null && c.proofs.isEmpty()) Text("Frequency hint · " + hint)
                }
            }
        },
        confirmButton = {
            if (!v.working) TextButton(onClick = { onSelect(v.target) }) { Text("Identify again") }
        },
        dismissButton = {
            TextButton(onClick = owner::dismiss) { Text(if (v.working) "Cancel" else "Close") }
        },
    )
}

/** One modal window, either over the live target screen or maximized for frozen inspection. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LowerSignalIdDialog(
    onDismissRequest: () -> Unit,
    title: @Composable () -> Unit,
    text: @Composable () -> Unit,
    confirmButton: @Composable () -> Unit,
    dismissButton: @Composable () -> Unit,
    maximized: Boolean = false,
    onMaximize: (() -> Unit)? = null,
    headerActions: @Composable () -> Unit = {},
) {
    Dialog(
        onDismissRequest = onDismissRequest,
        properties =
            DialogProperties(
                usePlatformDefaultWidth = false,
                dismissOnClickOutside = false,
                decorFitsSystemWindows = !maximized,
            ),
    ) {
        val window = (LocalView.current.parent as? DialogWindowProvider)?.window
        val color = AlertDialogDefaults.containerColor
        DisposableEffect(window, maximized, color) {
            val originalCutout =
                if (Build.VERSION.SDK_INT >= 28) window?.attributes?.layoutInDisplayCutoutMode
                else null
            window?.setDimAmount(if (maximized) 0f else .22f)
            if (maximized && window != null) configureDecoderWindow(window, color.toArgb())
            onDispose {
                if (maximized) {
                    window?.setBackgroundDrawable(ColorDrawable(android.graphics.Color.TRANSPARENT))
                    if (Build.VERSION.SDK_INT >= 28 && originalCutout != null && window != null) {
                        window.attributes =
                            window.attributes.apply { layoutInDisplayCutoutMode = originalCutout }
                    }
                }
            }
        }
        val scroll = rememberScrollState()
        BoxWithConstraints(
            Modifier.fillMaxSize()
                .then(if (maximized) Modifier.background(color) else Modifier)
                .safeDrawingPadding()
                .padding(if (maximized) 0.dp else 12.dp)
                .testTag("signal-id-result-window"),
            contentAlignment = Alignment.BottomCenter,
        ) {
            val height = maxHeight * if (maxWidth > maxHeight) .90f else .65f
            val panel =
                if (maximized) Modifier.fillMaxSize()
                else Modifier.widthIn(max = 420.dp).fillMaxWidth().heightIn(max = height)
            Surface(
                panel.testTag("signal-id-result"),
                shape = if (maximized) RectangleShape else AlertDialogDefaults.shape,
                color = color,
                tonalElevation = if (maximized) 0.dp else AlertDialogDefaults.TonalElevation,
            ) {
                Column(Modifier.padding(if (maximized) 12.dp else 24.dp)) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.weight(1f)) {
                            ProvideTextStyle(MaterialTheme.typography.headlineSmall) { title() }
                        }
                        if (onMaximize != null) {
                            TextButton(
                                onClick = onMaximize,
                                modifier = Modifier.testTag("signal-id-maximize"),
                            ) {
                                Text(if (maximized) "Restore" else "Maximize")
                            }
                        }
                        headerActions()
                    }
                    Spacer(Modifier.height(12.dp))
                    Column(Modifier.weight(1f, fill = maximized).verticalScroll(scroll)) {
                        ProvideTextStyle(MaterialTheme.typography.bodyMedium) { text() }
                    }
                    Spacer(Modifier.height(8.dp))
                    FlowRow(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                    ) {
                        dismissButton()
                        confirmButton()
                    }
                }
            }
        }
    }
}

@Composable
private fun SignalAnalysis(
    features: SignalFeatures,
    targetHz: Long,
    first: Double,
    last: Double,
    linear: Boolean,
    setLinear: (Boolean) -> Unit,
    robust: Boolean,
    setRobust: (Boolean) -> Unit,
    manualSpectrogram: SpectrogramView?,
    setSpectrogram: (SpectrogramView?) -> Unit,
    fullOverview: Boolean,
    setFullOverview: (Boolean) -> Unit,
    maximized: Boolean,
    change: (SignalTimeRange) -> Unit,
) {
    val automaticPower = features.power ?: return
    val envelope = features.envelope
    val power =
        remember(automaticPower, envelope, fullOverview) {
            if (fullOverview && envelope != null)
                envelope.envelopeDetail(SignalTimeRange(max(0.0, envelope.startMs), envelope.endMs))
                    ?: automaticPower
            else automaticPower
        }
    val bounds =
        envelope
            ?.let { SignalTimeRange(max(power.startMs, it.startMs), min(power.endMs, it.endMs)) }
            ?.takeIf { it.widthMs > 0 }
    val title =
        if (fullOverview) "Power relative to peak · full measured segment"
        else "Power relative to peak · " + features.displayedBursts + " displayed"
    val overviewHeight = if (maximized) 120.dp else 84.dp
    val detailHeight = if (maximized) 160.dp else 84.dp
    val reference =
        if (envelope?.stepMs == 1.0 / 64)
            "0 dB (1.0 linear) = peak 1 ms average; individual samples may exceed it."
        else "0 dB (1.0 linear) = peak overview power; individual windows may exceed it."
    if (envelope == null || bounds == null) {
        Plot(title, power, plotHeight = overviewHeight)
        Text(reference, style = MaterialTheme.typography.labelSmall)
        features.excerpt?.let {
            Plot(
                if (it.unit == "kHz") "Frequency offset from " + mhz(targetHz)
                else "Envelope within burst",
                it,
                plotHeight = detailHeight,
            )
        } ?: Text("No clean carrier-on excerpt.")
        return
    }
    val minimum = min(bounds.widthMs, envelope.stepMs)
    val start = features.selectedStartMs ?: bounds.startMs
    val width = features.selectedWidthMs ?: min(32.0, bounds.widthMs)
    val initial =
        remember(power, envelope) { SignalTimeRange(start, start + width).fitted(bounds, minimum) }
    val selection =
        if (first.isFinite() && last.isFinite())
            SignalTimeRange(first, last).fitted(bounds, minimum)
        else initial
    Plot(title, power, selection, bounds, minimum, change, plotHeight = overviewHeight)
    Text(reference, style = MaterialTheme.typography.labelSmall)
    TextButton(onClick = { setFullOverview(!fullOverview) }) {
        Text(if (fullOverview) "Automatic overview" else "Full observation")
    }
    Text(
        fmt(selection.startMs, 2) +
            " – " +
            fmt(selection.endMs, 2) +
            " ms · " +
            fmt(selection.widthMs, 2) +
            " ms selected",
        style = MaterialTheme.typography.labelSmall,
    )
    EnvelopeDisplayControls(linear, setLinear, robust, setRobust)
    val detail =
        remember(envelope, selection, linear) {
            envelope.envelopeDetail(selection)?.let { if (linear) it.linearPower() else it }
        }
    val limits =
        remember(envelope, selection, linear, robust) {
            if (robust) envelope.robustLimits(selection, linear) else null
        }
    detail?.let {
        Plot(
            "Envelope in selected range",
            it,
            limits = limits,
            timeRange = selection,
            plotHeight = detailHeight,
        )
    } ?: Text("No measured samples in this range.")
    val iq = features.analysisIq
    if (iq != null) {
        FrozenSignalViews(
            iq,
            selection,
            features.family.contains("FSK", ignoreCase = true),
            manualSpectrogram,
            setSpectrogram,
            maximized,
        )
    } else {
        Text("Complex detail unavailable for this observation; only measured power is available.")
        features.excerpt
            ?.takeIf { it.unit == "kHz" }
            ?.let {
                Plot(
                    "Frequency offset from " + mhz(targetHz) + " · automatic excerpt",
                    it,
                    plotHeight = detailHeight,
                )
            }
    }
}

private enum class RangeDrag {
    START,
    MOVE,
    END,
}

@Composable
internal fun Plot(
    title: String,
    p: SignalPlot,
    selection: SignalTimeRange? = null,
    bounds: SignalTimeRange? = null,
    minimum: Double = 0.0,
    change: ((SignalTimeRange) -> Unit)? = null,
    limits: Pair<Float, Float>? = null,
    timeRange: SignalTimeRange? = null,
    plotHeight: Dp = 84.dp,
) {
    val line = MaterialTheme.colorScheme.primary
    val axis = MaterialTheme.colorScheme.onSurfaceVariant
    val range = p.values.filter { it.isFinite() }
    if (range.isEmpty()) return
    val lo = limits?.first ?: if (p.unit == "dB") min(-1f, range.min()) else min(0f, range.min())
    val hi =
        limits?.second
            ?: max(lo + if (p.unit == "relative power") .000001f else 1f, max(0f, range.max()))
    val axisStart = timeRange?.startMs ?: p.startMs
    val axisEnd = timeRange?.endMs ?: p.endMs
    val span = max(p.stepMs, axisEnd - axisStart)
    val currentSelection by rememberUpdatedState(selection)
    val onChange by rememberUpdatedState(change)
    val chartModifier =
        if (selection != null && bounds != null && change != null) {
            val increment = max(minimum, bounds.widthMs / 40)
            Modifier.testTag("signal-envelope-selection")
                .semantics {
                    contentDescription = "Envelope time selection"
                    stateDescription =
                        fmt(selection.startMs, 2) +
                            " to " +
                            fmt(selection.endMs, 2) +
                            " milliseconds"
                    customActions =
                        listOf(
                            CustomAccessibilityAction("Move earlier") {
                                change(selection.move(-increment, bounds))
                                true
                            },
                            CustomAccessibilityAction("Move later") {
                                change(selection.move(increment, bounds))
                                true
                            },
                            CustomAccessibilityAction("Widen selection") {
                                change(selection.resizeEnd(increment, bounds, minimum))
                                true
                            },
                            CustomAccessibilityAction("Narrow selection") {
                                change(selection.resizeEnd(-increment, bounds, minimum))
                                true
                            },
                        )
                }
                .pointerInput(p, bounds, minimum) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        var range = currentSelection ?: return@awaitEachGesture
                        val left = (range.startMs - p.startMs) / span * size.width
                        val right = (range.endMs - p.startMs) / span * size.width
                        val handle = min(16.dp.toPx().toDouble(), (right - left) / 3)
                        val drag =
                            when {
                                down.position.x <= left + handle -> RangeDrag.START
                                down.position.x >= right - handle -> RangeDrag.END
                                else -> RangeDrag.MOVE
                            }
                        fun dragBy(pixels: Float) {
                            val delta = pixels * span / size.width.coerceAtLeast(1)
                            range =
                                when (drag) {
                                    RangeDrag.START -> range.resizeStart(delta, bounds, minimum)
                                    RangeDrag.END -> range.resizeEnd(delta, bounds, minimum)
                                    RangeDrag.MOVE -> range.move(delta, bounds)
                                }
                            onChange?.invoke(range)
                        }
                        val slop =
                            awaitHorizontalTouchSlopOrCancellation(down.id) { event, pixels ->
                                event.consume()
                                dragBy(pixels)
                            } ?: return@awaitEachGesture
                        horizontalDrag(slop.id) { event ->
                            dragBy(event.positionChange().x)
                            event.consume()
                        }
                    }
                }
        } else Modifier
    Text(title, style = MaterialTheme.typography.labelLarge)
    Text(
        if (p.unit == "relative power") "%.3g to %.3g %s".format(Locale.US, lo, hi, p.unit)
        else fmt(lo.toDouble()) + " to " + fmt(hi.toDouble()) + " " + p.unit,
        style = MaterialTheme.typography.labelSmall,
    )
    Canvas(Modifier.fillMaxWidth().height(plotHeight).then(chartModifier)) {
        fun x(ms: Double) =
            ((ms - axisStart) / span * size.width).toFloat().coerceIn(0f, size.width)
        fun y(value: Float) = size.height * (1 - ((value - lo) / (hi - lo)).coerceIn(0f, 1f))
        if (selection != null) {
            val left = x(selection.startMs)
            drawRect(
                line.copy(alpha = .14f),
                Offset(left, 0f),
                Size(x(selection.endMs) - left, size.height),
            )
        }
        for (mark in p.markers) drawLine(
            axis.copy(alpha = .45f),
            Offset(x(mark), 0f),
            Offset(x(mark), size.height),
        )
        drawLine(axis.copy(alpha = .5f), Offset(0f, y(0f)), Offset(size.width, y(0f)))
        var prior: Offset? = null
        p.values.forEachIndexed { i, v ->
            if (v.isFinite()) {
                val point = Offset(x(p.timeAt(i)), y(v))
                prior?.let { drawLine(line, it, point, 1.4.dp.toPx()) }
                prior = point
            } else prior = null
        }
        if (selection != null) {
            for (edge in listOf(selection.startMs, selection.endMs)) {
                val at = x(edge)
                drawLine(line, Offset(at, 0f), Offset(at, size.height), 1.dp.toPx())
                drawLine(
                    line,
                    Offset(at, size.height * .35f),
                    Offset(at, size.height * .65f),
                    4.dp.toPx(),
                )
            }
        }
    }
    Text(
        fmt(axisStart, 2) + " – " + fmt(axisEnd, 2) + " ms",
        style = MaterialTheme.typography.labelSmall,
    )
}
