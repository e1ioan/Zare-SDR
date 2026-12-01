package dev.carpathian.sdr

import android.hardware.GeomagneticField
import android.os.SystemClock
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.content.edit
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.carpathian.sdr.core.DeviceControl
import dev.carpathian.sdr.core.GainCapabilities
import dev.carpathian.sdr.core.RfSignalEstimate
import dev.carpathian.sdr.core.foxhunt.*
import dev.carpathian.sdr.core.satellite.pointing.PointingCalibration
import dev.carpathian.sdr.core.satellite.pointing.PointingSettings
import dev.carpathian.sdr.core.satellite.pointing.boomDirection
import java.util.UUID
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Everything the workspace panels draw; recomputed at display rate. */
internal data class FoxView(
    val targetHz: Long,
    val gainLabel: String,
    val live: Boolean,
    val replay: Boolean,
    val running: Boolean,
    val levelDbfs: Float?,
    val changeDb: Float?,
    val heading: HeadingSample?,
    val compassAvailable: Boolean,
    val trueNorth: Boolean,
    val calibrated: Boolean,
    val sweep: SweepSnapshot?,
    val ghost: SweepSnapshot?,
    val overload: OverloadState,
    val settling: Boolean,
    val hint: FoxHint,
    val hunt: FoxHunt?,
    val fix: FixResult?,
    val estimate: Pair<Double, Double>?,
    val estimateRadiusM: Double?,
    val location: FoxLocationState,
    val gainStep: GainStep,
    val offsetAvailable: Boolean,
    val lagSeconds: Double?,
    val snifferFraction: Float?,
    val canMark: Boolean,
)

/**
 * Full-screen receive-only direction finding on the current listening frequency. Opening it, MARK
 * and MAP issue no tune/start/stop/gain command; only the explicit Start radio and step-down
 * buttons do, through the normal user-command gate.
 */
@Composable
internal fun FoxHuntScreen(state: RadioState, onStart: () -> Unit, onDismiss: () -> Unit) {
    var page by rememberSaveable { mutableStateOf("ring") }
    var placingMarkId by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingPlacement by rememberSaveable { mutableStateOf<String?>(null) }
    fun back() {
        when {
            placingMarkId != null -> placingMarkId = null
            page != "ring" -> page = "ring"
            else -> onDismiss()
        }
    }
    Dialog(
        onDismissRequest = ::back,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        LiveImageLayerAnchor()
        val context = LocalContext.current
        val view = LocalView.current
        val radio = RadioService.radio
        val prefs = remember(context) { context.getSharedPreferences("radio", 0) }
        val store = remember(context) { FoxHuntStore.get(context) }
        val scope = rememberCoroutineScope()
        val lifecycleResumed = pointingResumed()
        var focused by remember { mutableStateOf(view.hasWindowFocus()) }
        DisposableEffect(view) {
            val listener = android.view.ViewTreeObserver.OnWindowFocusChangeListener { focused = it }
            view.viewTreeObserver.addOnWindowFocusChangeListener(listener)
            onDispose {
                if (view.viewTreeObserver.isAlive)
                    view.viewTreeObserver.removeOnWindowFocusChangeListener(listener)
            }
        }
        val resumed = lifecycleResumed && focused

        // Screen awake and orientation held while visible, released on pause and every dispose.
        val activity = context.pointingActivity()
        val window = (view.parent as? DialogWindowProvider)?.window ?: activity?.window
        DisposableEffect(activity, window, resumed) {
            val lease = if (activity != null && window != null) PointingWindowLease(activity, window) else null
            if (resumed) lease?.activate()
            onDispose { lease?.close() }
        }

        var toneOn by remember { mutableStateOf(prefs.getBoolean(FoxHuntPreferences.TONE, false)) }
        var night by remember { mutableStateOf(prefs.getBoolean(FoxHuntPreferences.NIGHT, false)) }
        var guide by rememberSaveable { mutableStateOf(!prefs.getBoolean(FoxHuntPreferences.GUIDE_SEEN, false)) }
        var sniffer by rememberSaveable { mutableStateOf(false) }
        var offsetMode by rememberSaveable { mutableStateOf(false) }
        var confirmClear by remember { mutableStateOf(false) }

        // The workspace has its own Dialog window, so it applies the app's bar policy itself, as
        // the other full-screen dialogs do: status bar hidden, navigation bar hidden when the
        // app's "Hide navigation bar" setting is on. Re-applied when the window regains focus,
        // for example after a permission prompt.
        val dialogWindow = (view.parent as? DialogWindowProvider)?.window
        val hideNavigation = remember(prefs) { prefs.getBoolean("fullscreen", true) }
        val windowColor = foxPalette(night).background.toArgb()
        DisposableEffect(dialogWindow, windowColor) {
            dialogWindow?.let { configureDecoderWindow(it, windowColor) }
            onDispose {}
        }
        DisposableEffect(dialogWindow, hideNavigation, focused) {
            dialogWindow?.let { w ->
                WindowCompat.getInsetsController(w, w.decorView).apply {
                    systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                    hide(WindowInsetsCompat.Type.statusBars())
                    if (hideNavigation) hide(WindowInsetsCompat.Type.navigationBars())
                    else show(WindowInsetsCompat.Type.navigationBars())
                }
            }
            onDispose {}
        }
        var message by remember { mutableStateOf<String?>(null) }

        val latestState by rememberUpdatedState(state)
        val session = remember { FoxHuntSession() }
        var tick by remember { mutableIntStateOf(0) }
        var settleUntil by remember { mutableLongStateOf(0L) }

        // Heading inputs: shared orientation owner, mount calibration bound to this phone, and
        // declination from the current fix or the satellite observer site.
        val repository = remember(context) { SatelliteRepository.get(context) }
        val satellites by repository.state.collectAsState()
        val binding by
            produceState<String?>(null, context) {
                value =
                    try {
                        withContext(Dispatchers.IO) { pointingDeviceBinding(context) }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        null
                    }
            }
        val storedCalibration = (satellites.pointing ?: PointingSettings()).calibration
        val calibrated = storedCalibration?.confirmedOn(binding) == true
        val calibration = storedCalibration?.takeIf { calibrated } ?: PointingCalibration()
        val location = rememberFoxLocation(resumed)
        val declinationSite =
            location.fix?.let { Triple(it.position.latitude, it.position.longitude, it.altitudeM) }
                ?: satellites.observer?.let { Triple(it.latitude, it.longitude, it.altitudeM) }
        val declination =
            remember(declinationSite?.first?.let { (it * 10).toInt() }, declinationSite?.second?.let { (it * 10).toInt() }) {
                declinationSite?.let { (lat, lon, alt) ->
                    GeomagneticField(lat.toFloat(), lon.toFloat(), alt.toFloat(), System.currentTimeMillis())
                        .declination
                        .toDouble()
                }
            }
        val latestDeclination by rememberUpdatedState(declination)
        val latestCalibration by rememberUpdatedState(calibration)
        val orientationOwner = pointingOrientationOwner()
        val lifecycle = LocalLifecycleOwner.current.lifecycle
        DisposableEffect(orientationOwner, lifecycle, resumed) {
            val lease = SatelliteOrientationLease(orientationOwner, lifecycle, resumed)
            onDispose { lease.close() }
        }
        // Only availability is drawn from this flow. Collecting the whole orientation state would
        // recompose the workspace at sensor rate (~50 Hz); headings reach the screen at the
        // display tick through the session instead.
        // The collected state is read only inside derivedStateOf, so a new pose does not
        // invalidate this composition; only an availability change does.
        val orientationState = orientationOwner.state.collectAsState()
        val compassAvailable by remember(orientationState) { derivedStateOf { orientationState.value.available } }
        LaunchedEffect(orientationOwner) {
            orientationOwner.state.collect { o ->
                val pose = o.pose ?: return@collect
                val d = latestDeclination
                val boom = boomDirection(pose.rotation, d ?: 0.0, latestCalibration) ?: return@collect
                // Pointing up or down leaves the horizontal heading undefined.
                if (abs(boom.elevation) > MAX_BOOM_ELEVATION_DEG) return@collect
                session.heading(
                    HeadingSample(pose.timestampNanos, boom.azimuth, d != null, headingQuality(pose.accuracy, o.headingAccuracyDegrees))
                )
            }
        }

        // Live reception and measurement path.
        val live = state.running && !state.replay && !state.simulated
        val targetHz = state.config.frequencyHz + state.channelOffsetHz
        val skirtHz = state.receiver.bandwidthHz
        val offsetAvailable =
            state.running && abs(state.channelOffsetHz + skirtHz) + skirtHz / 2 < state.usableBandwidthHz / 2
        val measuringSkirt = offsetMode && offsetAvailable
        val sweepContext =
            FoxSweepContext(
                targetHz,
                state.sourceId,
                "${state.config.gainIndex}|${state.programmedControls.toSortedMap()}",
                state.receiver.bandwidthHz,
                if (measuringSkirt) skirtHz else 0,
                (if (measuringSkirt) "skirt:" else "vfo:") + state.receiver.mode.name,
            )
        SideEffect { session.use(sweepContext) }
        DisposableEffect(resumed) {
            val release = if (resumed) radio.channelObservations.watch() else null
            onDispose { release?.invoke() }
        }
        LaunchedEffect(resumed, measuringSkirt) {
            if (!resumed || measuringSkirt) return@LaunchedEffect
            radio.channelObservations.state.collect { obs ->
                val s = latestState
                if (
                    obs == null ||
                        obs.source != s.sourceId ||
                        obs.frequencyHz != s.config.frequencyHz + s.channelOffsetHz ||
                        obs.receiver != s.receiver
                )
                    return@collect
                // Published on System.nanoTime; poses use elapsed realtime. Same clock rate.
                val t =
                    obs.timeMs * 1_000_000L + (SystemClock.elapsedRealtimeNanos() - System.nanoTime()) -
                        FoxHuntSession.LEVEL_LATENCY_NANOS
                val pairing = s.running && !s.replay && !s.simulated && SystemClock.elapsedRealtimeNanos() >= settleUntil
                session.level(t, obs.levelDbfs, pairing)
            }
        }
        LaunchedEffect(resumed, measuringSkirt) {
            if (!resumed || !measuringSkirt) return@LaunchedEffect
            var last: FloatArray? = null
            radio.state.collect { s ->
                if (!s.running || s.bins === last) return@collect
                last = s.bins
                val signal =
                    RfSignalEstimate.measure(
                        s.bins,
                        s.config.sampleRate,
                        s.channelOffsetHz + s.receiver.bandwidthHz,
                        s.receiver,
                        s.displayLevels.noiseDb,
                    )
                val t = SystemClock.elapsedRealtimeNanos() - SKIRT_LATENCY_NANOS
                val pairing = !s.replay && !s.simulated && SystemClock.elapsedRealtimeNanos() >= settleUntil
                session.level(t, signal.powerDbfs, pairing)
            }
        }
        LaunchedEffect(location.fix) { session.site(location.fix) }
        LaunchedEffect(resumed) {
            while (resumed && isActive) {
                session.refresh()
                tick++
                delay(DISPLAY_TICK_MS)
            }
        }

        // Hunts for this target. The active hunt is chosen explicitly; New hunt starts empty.
        LaunchedEffect(store) { store.load() }
        val hunts by store.hunts.collectAsState()
        var activeHuntId by rememberSaveable(targetHz) { mutableStateOf<String?>(null) }
        val forTarget = hunts.filter { it.targetHz == targetHz }.sortedByDescending { it.createdUtcMillis }
        val hunt = forTarget.firstOrNull { it.id == activeHuntId } ?: if (activeHuntId == null) forTarget.firstOrNull() else null
        val fix = remember(hunt) { hunt?.takeIf { it.marks.isNotEmpty() }?.usableFix() }

        val haptics = remember(context) { AndroidPointingHaptics(context) }
        DisposableEffect(haptics) { onDispose { haptics.dispose() } }

        // Tone: only while visible, the receiver plays, and a level is current.
        val tone = remember(context) { FoxHuntTone(context) { toneOn = false } }
        val toneActive = toneOn && resumed && state.running && !state.muted && !state.audioSuspended
        DisposableEffect(tone, toneActive) {
            if (toneActive) tone.start() else tone.stop()
            onDispose { tone.stop() }
        }

        // The display tick drives this frame; sensor and level callbacks never do. The clock is
        // read on every composition: other recompositions (radio state, location) must not judge
        // samples that arrived after a cached tick time as stale, which made the screen flicker.
        val now = tick.let { SystemClock.elapsedRealtimeNanos() }
        val heading = session.headings.newest?.takeIf { foxFresh(now - it.timeNanos, HEADING_FRESH_NANOS) }
        val haveLevel = session.hasLevel(now)
        val level = if (haveLevel) session.trend.current() else null
        val sweep = session.snapshot
        val scaleLow = sweep?.scaleLowDbfs ?: session.snifferLow
        val scaleHigh = sweep?.scaleHighDbfs ?: session.snifferHigh
        tone.pitch(level?.let { FoxTone.pitchHz(it, minOf(scaleLow, session.snifferLow), maxOf(scaleHigh, session.snifferHigh, scaleLow + 10)) } ?: 0.0)
        val settling = now < settleUntil
        val phone = location.fix?.takeIf { it.current(now) }
        val estimate =
            (fix as? FixResult.Estimate)?.let { e ->
                phone?.takeIf { it.accuracyM <= MAX_ARROW_ACCURACY_M }?.let { bearingAndDistance(it.position, e.position) }
            }
        val gainStep =
            FoxGainStep.down(
                state.sourceCapabilities?.gain as? GainCapabilities.Indexed,
                state.config.gainIndex,
                state.rfControls.filterIsInstance<DeviceControl.IntegerDeviceControl>(),
                state.programmedControls,
            )
        val markCount = hunt?.marks?.size ?: 0
        val hint =
            foxHint(
                FoxHintInputs(
                    running = state.running,
                    replay = state.replay || state.simulated,
                    haveLevel = haveLevel,
                    settling = settling,
                    overload = session.overload.state,
                    compassAvailable = compassAvailable,
                    compassQuality = heading?.quality,
                    trueNorth = heading?.trueNorth ?: (declination != null),
                    sweep = sweep,
                    markCount = markCount,
                    haveLocation = phone != null || hunt?.marks?.any { it.position != null } == true,
                    fix = fix,
                    channelSnrDb = state.rfSignal.snrDb.takeIf { state.running && it.isFinite() },
                )
            )
        val foxView =
            FoxView(
                targetHz = targetHz,
                gainLabel = foxGainLabel(state),
                live = live,
                replay = state.replay || state.simulated,
                running = state.running,
                levelDbfs = level,
                changeDb = if (haveLevel) session.trend.changeDb() else null,
                heading = heading,
                compassAvailable = compassAvailable,
                trueNorth = heading?.trueNorth ?: (declination != null),
                calibrated = calibrated,
                sweep = sweep,
                ghost = session.ghost,
                overload = session.overload.state,
                settling = settling,
                hint = hint,
                hunt = hunt,
                fix = fix,
                estimate = estimate,
                estimateRadiusM = (fix as? FixResult.Estimate)?.semiMajorM,
                location = location,
                gainStep = gainStep,
                offsetAvailable = offsetAvailable,
                lagSeconds = session.lagSeconds(),
                snifferFraction =
                    level?.let { ((it - session.snifferLow) / maxOf(session.snifferHigh - session.snifferLow, 6f)).coerceIn(0f, 1f) },
                canMark = live && haveLevel && heading != null && !settling,
            )

        fun mark() {
            val h = session.headings.newest ?: return
            if (!foxView.canMark) return
            val huntId = hunt?.id ?: activeHuntId ?: UUID.randomUUID().toString()
            activeHuntId = huntId
            val position = location.fix?.takeIf { it.current() }
            val beam = sweep?.beam as? BeamResult.Beam
            val m =
                FoxMark(
                    UUID.randomUUID().toString(),
                    huntId,
                    targetHz,
                    System.currentTimeMillis(),
                    position?.position,
                    position?.accuracyM,
                    false,
                    wrap360(h.azimuthDeg),
                    h.trueNorth,
                    h.quality,
                    beam?.widthDeg,
                    level,
                    foxView.gainLabel,
                    if (measuringSkirt) skirtHz else 0,
                )
            scope.launch {
                try {
                    store.update { all ->
                        val existing = all.firstOrNull { it.id == huntId }
                        if (existing != null) all.map { if (it.id == huntId) it.copy(marks = it.marks + m) else it }
                        else all + FoxHunt(huntId, targetHz, m.utcMillis, listOf(m))
                    }
                    haptics.pulse(true)
                    message =
                        if (position == null) "Mark saved without a location"
                        else if (!h.trueNorth) "Magnetic mark saved — not used on the map"
                        else "Mark saved · ${"%.0f".format(m.bearingDeg)}°"
                    if (position == null && h.trueNorth) pendingPlacement = m.id
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    message = "Mark not saved: ${e.message ?: "storage error"}"
                }
            }
        }
        fun editHunt(change: (FoxHunt) -> FoxHunt?) {
            val current = hunt ?: return
            scope.launch {
                runCatching {
                    store.update { all -> all.mapNotNull { if (it.id == current.id) change(it) else it } }
                }.onFailure { message = "Hunt not saved: ${it.message ?: "storage error"}" }
            }
        }
        fun stepDown() {
            val step = gainStep
            val issued =
                try {
                  radio.userCommands.run {
                    when (step) {
                        is GainStep.Indexed -> {
                            radio.requestGain(step.index)
                            prefs.edit {
                                putBoolean("rfManualV1", true)
                                putInt("rfGainIndexV1", step.index)
                            }
                        }
                        is GainStep.Controls -> radio.requestRfControls(step.values)
                        is GainStep.Unavailable -> Unit
                    }
                  }
                } catch (e: RuntimeException) {
                    message = "Gain not changed: ${e.message ?: "rejected by the source"}"
                    return
                }
            if (!issued) message = "Radio locked — unlock to change gain"
            else if (step !is GainStep.Unavailable) {
                settleUntil = SystemClock.elapsedRealtimeNanos() + GAIN_SETTLE_NANOS
                message = if (step is GainStep.Indexed) step.label else (step as GainStep.Controls).label
            }
        }

        FoxHuntContent(
            view = foxView,
            page = page,
            night = night,
            toneOn = toneOn,
            sniffer = sniffer,
            offsetMode = measuringSkirt,
            guide = guide,
            message = message,
            pendingPlacement = pendingPlacement?.takeIf { id -> hunt?.marks?.any { it.id == id && it.position == null } == true },
            placingMarkId = placingMarkId,
            hunts = forTarget,
            confirmClear = confirmClear,
            actions =
                FoxActions(
                    back = ::back,
                    start = onStart,
                    mark = ::mark,
                    map = { page = "map" },
                    newSweep = { session.newSweep() },
                    tone = {
                        toneOn = !toneOn
                        prefs.edit { putBoolean(FoxHuntPreferences.TONE, toneOn) }
                    },
                    night = {
                        night = !night
                        prefs.edit { putBoolean(FoxHuntPreferences.NIGHT, night) }
                    },
                    sniffer = { sniffer = !sniffer },
                    offset = { offsetMode = !offsetMode },
                    help = { guide = true },
                    closeGuide = { never ->
                        guide = false
                        if (never) prefs.edit { putBoolean(FoxHuntPreferences.GUIDE_SEEN, true) }
                    },
                    stepDown = ::stepDown,
                    dismissMessage = { message = null },
                    place = { id ->
                        pendingPlacement = null
                        placingMarkId = id
                        page = "map"
                    },
                    placed = { point ->
                        val id = placingMarkId
                        placingMarkId = null
                        if (id != null)
                            editHunt { h ->
                                h.copy(
                                    marks =
                                        h.marks.map {
                                            if (it.id == id)
                                                it.copy(position = point, positionAccuracyM = FoxMark.MANUAL_POSITION_SIGMA_M, manualPosition = true)
                                            else it
                                        }
                                )
                            }
                    },
                    undo = { editHunt { h -> h.copy(marks = h.marks.dropLast(1)) } },
                    delete = { id -> editHunt { h -> h.copy(marks = h.marks.filterNot { it.id == id }) } },
                    clear = { confirmClear = true },
                    confirmClear = { yes ->
                        confirmClear = false
                        if (yes) {
                            editHunt { null }
                            activeHuntId = UUID.randomUUID().toString()
                        }
                    },
                    newHunt = { activeHuntId = UUID.randomUUID().toString() },
                    selectHunt = { id -> activeHuntId = id },
                    requestPrecise = location.requestPrecise,
                    requestApproximate = location.requestApproximate,
                ),
        )
    }
}

internal fun headingQuality(sensorAccuracy: Int, headingAccuracyDeg: Double?): HeadingQuality =
    when {
        sensorAccuracy >= 3 && (headingAccuracyDeg == null || headingAccuracyDeg <= 15) -> HeadingQuality.GOOD
        sensorAccuracy >= 2 && (headingAccuracyDeg == null || headingAccuracyDeg <= 30) -> HeadingQuality.LOW
        else -> HeadingQuality.UNRELIABLE
    }

/** Applied gain as the user knows it; Auto stays explicit. */
internal fun foxGainLabel(state: RadioState): String {
    if (state.programmedControls.isNotEmpty()) {
        val ints = state.rfControls.filterIsInstance<DeviceControl.IntegerDeviceControl>()
        val auto = ints.firstOrNull { it.gainEffect == dev.carpathian.sdr.core.GainEffect.AUTOMATIC }
        if (auto != null && state.programmedControls[auto.id] == 1) return "Auto"
        return ints
            .filter { it.gainEffect != null && it.gainEffect != dev.carpathian.sdr.core.GainEffect.AUTOMATIC }
            .joinToString(" · ") { c ->
                val v = state.programmedControls[c.id] ?: c.defaultValue
                "${c.label.substringBefore(' ')} $v${if (c.unit == "dB") " dB" else ""}"
            }
            .ifEmpty { "RF gain" }
    }
    if (!state.running) return "—"
    return state.config.gainIndex?.let { "Gain step $it" } ?: "Auto"
}

/**
 * A sample of age [ageNanos] is current. Sensor and location timestamps may run slightly ahead of
 * elapsed realtime; a small negative age is still current, not missing.
 */
internal fun foxFresh(ageNanos: Long, limitNanos: Long) = ageNanos in -FOX_CLOCK_SKEW_NANOS..limitNanos

internal const val FOX_CLOCK_SKEW_NANOS = 250_000_000L
private const val DISPLAY_TICK_MS = 50L
private const val MAX_BOOM_ELEVATION_DEG = 50.0
private const val HEADING_FRESH_NANOS = 500_000_000L
private const val GAIN_SETTLE_NANOS = 1_500_000_000L
/** Proposed: spectrum publication (≤20 Hz) plus FFT averaging delay for the skirt path. */
private const val SKIRT_LATENCY_NANOS = 80_000_000L
private const val MAX_ARROW_ACCURACY_M = 100.0
