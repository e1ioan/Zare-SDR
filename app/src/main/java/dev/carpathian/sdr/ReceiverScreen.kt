@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)

package dev.carpathian.sdr

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.pointerInteropFilter
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.edit
import dev.carpathian.sdr.channels.AppTabs
import dev.carpathian.sdr.core.Channel
import dev.carpathian.sdr.core.DemodMode
import dev.carpathian.sdr.core.DisplayLevels
import dev.carpathian.sdr.core.FrequencyViewport
import dev.carpathian.sdr.core.KnownBands
import dev.carpathian.sdr.core.RdsAvailability
import dev.carpathian.sdr.core.SpectrumGuide
import dev.carpathian.sdr.core.WaterfallHistory
import dev.carpathian.sdr.core.WavPhase
import dev.carpathian.sdr.core.WavPlaybackState
import java.util.Locale
import kotlin.math.roundToInt
import kotlin.math.roundToLong

private val Cyan: Color
    @Composable get() = receiverChrome(Color(0xFF4DD3E4))
private val Gold: Color
    @Composable get() = receiverChrome(Color(0xFFE7B35B))
private val Muted: Color
    @Composable get() = receiverChrome(Color(0xFF9AAFBF))
private val Graph: Color
    @Composable get() = receiverSurface(Color(0xFF07111C), Color.Black)
private val Panel: Color
    @Composable get() = receiverSurface(Color(0xFF202F3D))
private val ButtonSurface: Color
    @Composable get() = receiverSurface(Color(0xFF263949), Color(0xFF202020))

/**
 * Receiver-only presentation. Source ownership, file actions and lifecycle stay in
 * MainActivity/controller.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ReceiverScreen(
    state: RadioState,
    source: String,
    frequencyHz: Long,
    starting: Boolean,
    busy: Boolean,
    viewport: FrequencyViewport,
    levels: DisplayLevels,
    smoothing: Boolean,
    history: WaterfallHistory,
    fine: Boolean,
    onFineChange: (Boolean) -> Unit,
    onGestureStart: () -> Unit,
    onGraphAction: (String, Long) -> Unit,
    onFrequency: () -> Unit,
    onStep: (Long) -> Unit,
    onTransform: (Float, Float) -> Unit,
    onTune: (Int) -> Unit,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onCancelStart: () -> Unit,
    onRecord: () -> Unit,
    onUndo: () -> Unit,
    canUndo: Boolean,
    onVolume: (Float) -> Unit,
    onMute: () -> Unit,
    onLockChange: (Boolean) -> Unit,
    onPanel: (String) -> Unit,
    onMode: (DemodMode) -> Unit,
    stations: List<Channel>,
    step: Long,
    onStepChange: (Long) -> Unit,
    wav: WavPlaybackState,
    onSaveChannel: () -> Unit,
    canSave: Boolean,
    onNavigate: (String) -> Unit,
    onDigit: (Long) -> Unit,
    onQuick: () -> Unit,
    gainLabel: String,
    rds: RdsState,
    activeDecoder: String?,
    decoderStatus: String,
    onOpenDecoder: () -> Unit,
    notificationBlocked: Boolean,
    onEnableNotifications: () -> Unit,
    currentBand: dev.carpathian.sdr.core.BandShortcut? = null,
    onFlankTune: (Int, Boolean) -> Unit = { offset, _ -> onTune(offset) },
    onRecallStation: ((String) -> Unit)? = null,
    channelControls: @Composable () -> Unit,
) {
    val graphColors = LocalGraphColors.current
    val spectrumFraction = LocalSpectrumFraction.current
    val monochrome = LocalReceiverAppearance.current.black
    val focusContext = LocalFocusContext.current
    val snapToSignal = LocalSnapToSignal.current
    val projection = rememberReceiverProjection(state, viewport, focusContext)
    val showRds =
        !wav.active && rds.enabled && RdsAvailability.accepts(frequencyHz, state.receiver.mode)
    val detached = state.status.contains("detach", true) || state.status.contains("unplug", true)
    var showDetach by remember(state.status) { mutableStateOf(true) }
    LaunchedEffect(state.status) {
        if (detached) {
            kotlinx.coroutines.delay(2500)
            showDetach = false
        }
    }
    val context = androidx.compose.ui.platform.LocalContext.current
    var readout by remember { mutableStateOf<String?>(null) }
    var readoutRevision by remember { mutableIntStateOf(0) }
    var menuFrequencyHz by remember { mutableStateOf<Long?>(null) }
    fun inspect(hz: Double, db: Float) {
        readoutRevision++
        readout =
            "%.6f MHz · %s dBFS"
                .format(
                    Locale.US,
                    hz / 1e6,
                    if (db.isFinite()) "%.0f".format(Locale.US, db) else "—",
                )
    }
    fun inspectSpectrum(hz: Double) {
        val f = (hz - projection.capture.lowHz) / projection.capture.widthHz
        val index = (f * state.bins.size).toInt().coerceIn(0, state.bins.lastIndex)
        inspect(hz, if (f in 0.0..1.0) state.bins[index] else Float.NaN)
    }
    fun tuneAbsolute(hz: Double, flankPeak: Boolean? = null) {
        val live = RadioService.radio.state.value
        if (
            live.sourceId == state.sourceId &&
                live.config.frequencyHz == state.config.frequencyHz &&
                live.config.sampleRate == state.config.sampleRate
        ) {
            val offset = (hz - live.config.frequencyHz).roundToInt()
            if (flankPeak == null) onTune(offset) else onFlankTune(offset, flankPeak)
        }
    }
    val focusActions =
        rememberFocusGraphActions(
            state,
            projection,
            viewport,
            focusContext,
            busy || starting || wav.active,
            onTransform,
            inspect = { hz, _, _ -> inspectSpectrum(hz) },
            tune = { hz -> tuneAbsolute(hz) },
            menu = { hz -> menuFrequencyHz = hz.roundToLong() },
            snapToSignal = snapToSignal,
            tuneFlank = { hz, peak -> tuneAbsolute(hz, peak) },
        )
    LaunchedEffect(readoutRevision) {
        if (readout != null) {
            kotlinx.coroutines.delay(2000)
            readout = null
        }
    }
    // component:foxhunt:begin
    var foxHunt by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    if (foxHunt) FoxHuntScreen(state, onStart = onStart, onDismiss = { foxHunt = false })
    // component:foxhunt:end
    val workspace = LocalSignalTargetHost.current.workspace
    val targetEntry by workspace.entry.collectAsState()
    val result: @Composable () -> Unit = {
        SignalIdDialog(
            state,
            onPanel = { decoder ->
                workspace.close()
                onPanel(decoder)
            },
            onSelect = { newTarget ->
                RadioService.signalId.dismiss()
                if (workspace.entry.value == null) workspace.retry(newTarget)
            },
        )
    }
    val entry = workspace.entryFor(targetEntry, state.sourceId)
    if (entry == null) result()
    else {
        SignalTargetDialog(
            state,
            entry,
            viewport,
            levels,
            history,
            step,
            cancel = {
                RadioService.signalId.dismiss()
                workspace.close()
            },
            result = result,
        )
    }
    menuFrequencyHz?.let { hz ->
        AlertDialog(
            onDismissRequest = { menuFrequencyHz = null },
            title = { Text("Frequency actions") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    listOf("Save channel", "Tune and record", "Copy frequency").forEach { action ->
                        TextButton(
                            onClick = {
                                menuFrequencyHz = null
                                onGraphAction(action, hz)
                            }
                        ) {
                            Text(action)
                        }
                    }
                    TextButton(
                        onClick = {
                            menuFrequencyHz = null
                            onQuick()
                        }
                    ) {
                        Text("RF gain / SQL")
                    }
                    TextButton(
                        onClick = {
                            menuFrequencyHz = null
                            onPanel("Display levels")
                        }
                    ) {
                        Text("Display")
                    }
                    TextButton(
                        onClick = {
                            menuFrequencyHz = null
                            workspace.open(hz)
                        }
                    ) {
                        Text("Identify signal")
                    }
                    TextButton(
                        onClick = {
                            menuFrequencyHz = null
                            RadioService.signalId.captureSpectrum(hz)
                        }
                    ) {
                        Text("Spectrogram")
                    }
                }
            },
            confirmButton = {
                LiveImageLayerAnchor()
                TextButton(onClick = { menuFrequencyHz = null }) { Text("Close") }
            },
        )
    }
    val windowSize = LocalWindowInfo.current.containerSize
    val axisHeight = with(LocalDensity.current) { (12.sp.toPx() + 10.dp.toPx()).toDp() }
    val landscape = windowSize.width > windowSize.height
    var mainMenu by remember { mutableStateOf(false) }
    var stepMenu by remember { mutableStateOf(false) }
    var expanded by remember { mutableStateOf(false) }
    val canTune = state.running && !state.tuningLocked && !starting && !busy
    val active = state.running || wav.active
    val recordLabel =
        when {
            wav.phase == WavPhase.ERROR -> "Files !"
            wav.active -> "Files"
            state.audioRecording -> "● ${state.recordingFrames/64000}s"
            state.audioFinalizing -> "Saving…"
            state.capturing -> "IQ…"
            state.recordingStatus.startsWith("WAV discarded") ||
                state.recordingStatus.startsWith("Cannot record") -> "REC !"
            state.recordingStatus.startsWith("WAV saved") -> "REC ✓"
            else -> "REC"
        }
    val frequency: @Composable (Boolean) -> Unit = { centered ->
        Column(
            Modifier.fillMaxWidth(),
            horizontalAlignment = if (centered) Alignment.CenterHorizontally else Alignment.Start,
        ) {
            if (wav.active) {
                Text("WAV PLAYBACK", fontSize = if (centered) 22.sp else 18.sp, color = Cyan)
                Text(wav.name, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    "${audioTime(wav.positionMs)} / ${audioTime(wav.durationMs)} · RF display frozen",
                    fontSize = 11.sp,
                    color = Muted,
                )
            } else {
                if (!centered) Text("TUNED FREQUENCY", color = Muted, fontSize = 11.sp)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    DigitFrequency(
                        frequencyHz,
                        centered,
                        !state.tuningLocked && !starting && !busy,
                        onFrequency,
                        onDigit,
                    )
                    IconButton(
                        onClick = onSaveChannel,
                        enabled = canSave,
                        modifier = Modifier.semantics { contentDescription = "Save channel" },
                    ) {
                        Text("★", color = Gold, fontSize = 22.sp)
                    }
                }
                FlowRow(verticalArrangement = Arrangement.spacedBy(0.dp)) {
                    Text(
                        "MHz · ${state.receiver.mode}${if(state.receiver.mode==DemodMode.WFM) " · Mono" else ""}${if(state.tuningLocked) " · LOCKED" else ""}",
                        color = Muted,
                        fontSize = 11.sp,
                    )
                    Text(
                        " · $gainLabel ▾",
                        color = Cyan,
                        fontSize = 11.sp,
                        modifier = Modifier.clickable(onClick = onQuick).padding(vertical = 4.dp),
                    )
                    if (state.receiver.mode != DemodMode.WFM)
                        Text(
                            " · SQL ${if(state.receiver.squelchEnabled) if(state.squelchOpen) "open" else "closed" else "off"}",
                            color = Muted,
                            fontSize = 10.sp,
                            modifier =
                                Modifier.clickable(onClick = onQuick).padding(vertical = 4.dp),
                        )
                }
            }
            ReceiverDecoderStrip(
                activeDecoder,
                decoderStatus,
                showRds,
                rds,
                state.running,
                onOpenDecoder,
            )
        }
    }
    val stepControls: @Composable () -> Unit = {
        CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides 32.dp) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ConceptButton("− Step", Modifier.weight(1f), enabled = canTune, height = 32) {
                    onStep(if (fine) -1 else -step)
                }
                Box(Modifier.weight(1f)) {
                    ConceptButton(
                        if (fine) "Fine · ${KnownBands.stepLabel(step)}"
                        else KnownBands.stepLabel(step),
                        Modifier.fillMaxWidth(),
                        height = 32,
                    ) {
                        stepMenu = true
                    }
                    DropdownMenu(expanded = stepMenu, onDismissRequest = { stepMenu = false }) {
                        listOf(
                                1L,
                                10L,
                                100L,
                                500L,
                                1_000L,
                                5_000L,
                                10_000L,
                                12_500L,
                                25_000L,
                                50_000L,
                                100_000L,
                                step,
                            )
                            .distinct()
                            .sorted()
                            .forEach { value ->
                                DropdownMenuItem(
                                    text = {
                                        Text(
                                            (if (value == step) "✓ " else "") +
                                                KnownBands.stepLabel(value) +
                                                (if (
                                                    value ==
                                                        dev.carpathian.sdr.core.StepDefaults
                                                            .forReceiver(
                                                                frequencyHz,
                                                                state.receiver.mode,
                                                            )
                                                )
                                                    " · Default"
                                                else "")
                                        )
                                    },
                                    enabled = !state.tuningLocked,
                                    onClick = {
                                        onFineChange(false)
                                        onStepChange(value)
                                        stepMenu = false
                                    },
                                )
                            }
                        DropdownMenuItem(
                            text = { Text(if (fine) "✓ Fine" else "Fine") },
                            enabled = !state.tuningLocked,
                            onClick = {
                                onFineChange(true)
                                stepMenu = false
                            },
                        )
                    }
                }
                ConceptButton("+ Step", Modifier.weight(1f), enabled = canTune, height = 32) {
                    onStep(if (fine) 1 else step)
                }
            }
        }
    }
    val transport: @Composable () -> Unit = {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = if (starting) onCancelStart else if (active) onStop else onStart,
                enabled = starting || active || (!busy && !state.tuningLocked),
                shape = RoundedCornerShape(8.dp),
                colors =
                    ButtonDefaults.buttonColors(
                        containerColor =
                            if (active) ButtonSurface else receiverChrome(Color(0xFF246173)),
                        contentColor = Color.White,
                    ),
                contentPadding = PaddingValues(horizontal = 12.dp),
                modifier = Modifier.weight(1f).heightIn(min = 48.dp),
            ) {
                Text(if (starting) "Cancel start" else if (active) "Stop" else "Start USB")
            }
            ConceptButton(
                recordLabel,
                Modifier.weight(1f),
                enabled = !busy,
                recording = state.audioRecording || state.capturing,
                onClick = onRecord,
            )
        }
    }
    val undo: @Composable () -> Unit = {
        IconButton(
            onClick = onUndo,
            enabled = canUndo,
            modifier = Modifier.size(40.dp).semantics { contentDescription = "Undo tuning" },
        ) {
            Text("↶", fontSize = 23.sp, color = if (canUndo) Cyan else Muted.copy(alpha = .35f))
        }
    }
    val volume: @Composable () -> Unit = {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            undo()
            TextButton(onClick = onMute, contentPadding = PaddingValues(4.dp)) {
                Text(
                    if (state.muted) "MUTE" else "VOL",
                    color = if (state.muted) Gold else Muted,
                    fontSize = 11.sp,
                )
            }
            ReceiverSlider(
                value = state.volume,
                onChange = onVolume,
                label = "Audio volume",
                modifier = Modifier.weight(1f).semantics { contentDescription = "Audio volume" },
            )
        }
    }
    val plot: @Composable (Modifier) -> Unit = { modifier ->
        Surface(modifier, shape = RoundedCornerShape(14.dp), color = Graph) {
            Column(Modifier.padding(horizontal = 6.dp, vertical = 3.dp)) {
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 20.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        if (wav.active) "RF DISPLAY FROZEN"
                        else "SPECTRUM · ${currentBand?.band?.label ?: "Bands"} ▾",
                        color = Cyan,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier =
                            Modifier.weight(1f)
                                .clickable { onPanel("Bands") }
                                .padding(vertical = 3.dp),
                    )
                    Text(
                        if (wav.active) "WAV · no IQ data"
                        else if (focusContext && projection.hasFlanks)
                            "%.3f MHz capture · %.0f kHz focus"
                                .format(
                                    Locale.US,
                                    projection.capture.widthHz / 1e6,
                                    projection.focus.widthHz / 1000,
                                )
                        else
                            "%.3f MS/s · %.0f kHz"
                                .format(
                                    Locale.US,
                                    state.config.sampleRate / 1e6,
                                    projection.focus.widthHz / 1000,
                                ),
                        color = Muted,
                        fontSize = 10.sp,
                    )
                }
                readout?.let { Text(it, color = Cyan, fontSize = 12.sp) }
                Spectrum(
                    state,
                    levels,
                    viewport,
                    smoothing,
                    Modifier.fillMaxWidth().weight(spectrumFraction),
                    onTransform,
                    onTune,
                    stations,
                    step,
                    onGestureStart,
                    { x, _ -> inspectSpectrum(projection.frequencyAt(x.toDouble())) },
                    onMenu = { x ->
                        menuFrequencyHz = projection.frequencyAt(x.toDouble()).roundToLong()
                    },
                    splitFraction = spectrumFraction,
                    currentBand = currentBand,
                    projection = projection,
                    focusActions = focusActions,
                    onRecallStation = onRecallStation,
                )
                SpectrumAxis(
                    state,
                    viewport,
                    step,
                    Modifier.fillMaxWidth().height(axisHeight),
                    currentBand = currentBand,
                    projection = projection,
                )
                Box(
                    Modifier.fillMaxWidth()
                        .weight(1f - spectrumFraction)
                        .clipToBounds()
                        .testTag("receiver-waterfall")
                ) {
                    AndroidView(
                        factory = { WaterfallView(it) },
                        update = {
                            it.onTune = { fraction ->
                                onTune(
                                    (projection.frequencyAt(fraction.toDouble()) -
                                            state.config.frequencyHz)
                                        .roundToInt()
                                )
                            }
                            it.onGestureStart = onGestureStart
                            it.onInspect = { x, y ->
                                val frequency = projection.frequencyAt(x.toDouble())
                                inspect(frequency, history.levelAt(frequency, y))
                            }
                            it.focusActions = focusActions?.copy(menu = null)
                            it.onInspectAbsolute = { hz, db -> inspect(hz, db) }
                            it.onTransform = onTransform
                            it.update(
                                history,
                                levels.floorDb,
                                state.waterfallVersion,
                                viewport,
                                state.channelOffsetHz.toFloat() / state.config.sampleRate + 0.5f,
                                state.tuningLocked,
                                levels.rangeDb,
                                state.receiver.bandwidthHz,
                                if (state.receiver.mode == DemodMode.USB) 1
                                else if (state.receiver.mode == DemodMode.LSB) -1 else 0,
                                state.config.sampleRate,
                                graphColors.waterfall,
                                monochrome,
                                waterfallFraction = 1f - spectrumFraction,
                                centerHz = state.config.frequencyHz,
                                listeningHz = state.config.frequencyHz + state.channelOffsetHz,
                                projection = projection,
                            )
                        },
                        modifier = Modifier.fillMaxSize(),
                    )
                    HoldRadioLock(
                        state.tuningLocked,
                        onLockChange,
                        Modifier.align(AbsoluteAlignment.BottomRight)
                            .padding(6.dp)
                            .background(Panel.copy(alpha = .92f), RoundedCornerShape(12.dp)),
                    )
                }
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 20.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        "%.3f".format(Locale.US, projection.visible.lowHz / 1e6),
                        color = Muted,
                        fontSize = 10.sp,
                    )
                    Text(
                        if (wav.active) "RF frozen"
                        else if (state.rfSignal.powerDbfs.isFinite())
                            "%.0f dBFS · SNR %s dB"
                                .format(
                                    Locale.US,
                                    state.rfSignal.powerDbfs,
                                    if (state.rfSignal.snrDb.isFinite())
                                        "≈ %.0f".format(Locale.US, state.rfSignal.snrDb)
                                    else "—",
                                )
                        else "RF level — · SNR —",
                        color = Muted,
                        fontSize = 10.sp,
                    )
                    Text(
                        "%.3f".format(Locale.US, projection.visible.highHz / 1e6),
                        color = Muted,
                        fontSize = 10.sp,
                    )
                }
            }
        }
    }
    CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides 44.dp) {
        Column(
            Modifier.fillMaxSize()
                .windowInsetsPadding(
                    WindowInsets.safeDrawing.only(
                        WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom
                    )
                )
                .windowInsetsPadding(WindowInsets.captionBar)
        ) {
            ReceiverHeader(
                source,
                state,
                wav,
                starting,
                landscape,
                expanded,
                { expanded = !expanded },
                activeDecoder,
                onPanel,
                onQuick,
                { workspace.open(it) },
                onFoxHunt = { foxHunt = true }, // component:foxhunt:line
            )
            Column(
                Modifier.weight(1f).fillMaxWidth().padding(horizontal = 8.dp),
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                if (notificationBlocked)
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "Playback notifications blocked",
                            fontSize = 11.sp,
                            color = Gold,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(
                            onClick = onEnableNotifications,
                            contentPadding = PaddingValues(horizontal = 6.dp),
                        ) {
                            Text("Enable", fontSize = 11.sp)
                        }
                    }
                // Never hide startup failures behind the diagnostic panel or a clipped graph.
                if (wav.phase == WavPhase.ERROR) {
                    Text(
                        wav.status,
                        color = Gold,
                        fontSize = 12.sp,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.fillMaxWidth().clickable { onPanel("Recordings") },
                    )
                } else if (
                    !wav.active &&
                        (starting ||
                            (!state.running &&
                                state.status != "Idle" &&
                                state.status != "Stopped") ||
                            (state.running &&
                                (state.status.startsWith("Opening") ||
                                    state.status.startsWith("Connecting"))))
                ) {
                    Text(
                        if (detached && !showDetach) "Receiver stopped · Start USB to reconnect"
                        else state.status,
                        color = Gold,
                        fontSize = 12.sp,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.fillMaxWidth().clickable { onPanel("Diagnostics") },
                    )
                }
                if (landscape) {
                    Row(
                        Modifier.weight(1f).fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        plot(Modifier.weight(1f).fillMaxHeight())
                        if (!expanded)
                            Surface(
                                Modifier.width(232.dp).fillMaxHeight(),
                                shape = RoundedCornerShape(14.dp),
                                color = Panel,
                            ) {
                                Column(
                                    Modifier.padding(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    Column(
                                        Modifier.weight(1f).verticalScroll(rememberScrollState()),
                                        verticalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        frequency(false)
                                        channelControls()
                                        ModeButtons(true, state, onMode, !wav.active)
                                        volume()
                                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                            ConceptButton("Settings", Modifier.weight(1f)) {
                                                onPanel("Controls")
                                            }
                                            ConceptButton("Channels", Modifier.weight(1f)) {
                                                onPanel("Saved")
                                            }
                                        }
                                    }
                                    transport()
                                }
                            }
                    }
                } else {
                    frequency(true)
                    stepControls()
                    channelControls()
                    plot(Modifier.fillMaxWidth().weight(1f))
                    ModeButtons(false, state, onMode, !wav.active)
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        undo()
                        TextButton(onClick = onMute, contentPadding = PaddingValues(2.dp)) {
                            Text(
                                if (state.muted) "MUTE" else "VOL",
                                fontSize = 10.sp,
                                color = Muted,
                            )
                        }
                        ReceiverSlider(
                            value = state.volume,
                            onChange = onVolume,
                            label = "Audio volume",
                            modifier =
                                Modifier.weight(1f).semantics {
                                    contentDescription = "Audio volume"
                                },
                        )
                        Button(
                            onClick =
                                if (starting) onCancelStart else if (active) onStop else onStart,
                            enabled = starting || active || (!busy && !state.tuningLocked),
                            shape = RoundedCornerShape(8.dp),
                            contentPadding = PaddingValues(horizontal = 8.dp),
                            colors =
                                ButtonDefaults.buttonColors(
                                    containerColor =
                                        if (active) ButtonSurface
                                        else receiverChrome(Color(0xFF246173)),
                                    contentColor = Color.White,
                                ),
                        ) {
                            Text(
                                if (starting) "Cancel" else if (active) "Stop" else "Start",
                                fontSize = 12.sp,
                            )
                        }
                        ConceptButton(
                            recordLabel,
                            enabled = !busy,
                            recording = state.audioRecording || state.capturing,
                            onClick = onRecord,
                        )
                    }
                }
                AppTabs("Radio", onNavigate)
            }
        }
    }
}

@Composable
private fun ConceptButton(
    text: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    height: Int = 44,
    recording: Boolean = false,
    onClick: () -> Unit,
) {
    Button(
        onClick = onClick,
        modifier = modifier.heightIn(min = height.dp),
        enabled = enabled,
        shape = RoundedCornerShape(8.dp),
        colors =
            ButtonDefaults.buttonColors(
                containerColor =
                    if (recording) receiverChrome(Color(0xFF8D3340)) else ButtonSurface,
                contentColor = receiverChrome(Color(0xFFF0F4FA)),
                disabledContainerColor = ButtonSurface.copy(alpha = 0.45f),
                disabledContentColor = Muted.copy(alpha = 0.35f),
            ),
        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 6.dp),
    ) {
        Text(text, fontSize = 12.sp, maxLines = 1)
    }
}

@Composable
private fun ModeButtons(
    landscape: Boolean,
    state: RadioState,
    onMode: (DemodMode) -> Unit,
    allowChanges: Boolean = true,
) {
    val modes = listOf("WFM", "NFM", "AM", "USB", "LSB")
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        (if (landscape) modes.chunked(3) else listOf(modes)).forEach { row ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                row.forEach { mode ->
                    Button(
                        onClick = { onMode(DemodMode.valueOf(mode)) },
                        enabled =
                            allowChanges &&
                                !state.tuningLocked &&
                                mode in listOf("WFM", "NFM", "AM", "USB", "LSB") &&
                                (!state.simulated || !state.running || state.replay),
                        modifier = Modifier.weight(1f).heightIn(min = 36.dp),
                        shape = RoundedCornerShape(8.dp),
                        colors =
                            ButtonDefaults.buttonColors(
                                containerColor =
                                    if (mode == state.receiver.mode.name)
                                        receiverChrome(Color(0xFF246173))
                                    else ButtonSurface,
                                contentColor = Color.White,
                                disabledContainerColor = ButtonSurface.copy(alpha = 0.5f),
                                disabledContentColor = Muted.copy(alpha = 0.35f),
                            ),
                        contentPadding = PaddingValues(2.dp),
                    ) {
                        Text(mode, fontSize = 12.sp)
                    }
                }
                if (landscape && row.size < 3) Spacer(Modifier.weight((3 - row.size).toFloat()))
            }
        }
    }
}
