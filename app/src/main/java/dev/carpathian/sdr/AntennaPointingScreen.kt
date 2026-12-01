package dev.carpathian.sdr

import android.content.res.Configuration
import android.hardware.GeomagneticField
import android.os.SystemClock
import android.view.Surface
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import dev.carpathian.sdr.core.satellite.*
import dev.carpathian.sdr.core.satellite.pointing.*
import java.time.Duration
import java.time.Instant
import kotlin.math.*
import kotlinx.coroutines.*

/** Guidance only: deliberately receives no radio/decoder/recording command owner. */
@Composable
internal fun AntennaPointingScreen(
    entry: SatelliteEntry?,
    data: SatelliteData,
    selected: SatellitePass?,
    repository: SatelliteRepository,
    onDismiss: () -> Unit,
) {
    var scene by rememberSaveable { mutableStateOf("Guide") }
    var refId by rememberSaveable { mutableStateOf<String?>(null) }
    var refName by rememberSaveable { mutableStateOf("") }
    var landmarkAz by rememberSaveable { mutableStateOf<Double?>(null) }
    var pitch by rememberSaveable { mutableStateOf(false) }
    var calibrationDelay by rememberSaveable { mutableIntStateOf(5) }
    var selectedAos by
        rememberSaveable(entry?.catalogNumber) { mutableStateOf(selected?.horizonRise?.toString()) }
    var job by remember { mutableStateOf<Job?>(null) }
    fun back() {
        job?.cancel()
        if (scene == "Guide") onDismiss() else scene = "Guide"
    }
    Dialog(
        onDismissRequest = ::back,
        properties =
            DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        LiveImageLayerAnchor()
        val context = LocalContext.current
        val view = LocalView.current
        val lifecycleResumed = pointingResumed()
        var focused by remember { mutableStateOf(view.hasWindowFocus()) }
        DisposableEffect(view) {
            val listener =
                android.view.ViewTreeObserver.OnWindowFocusChangeListener { focused = it }
            view.viewTreeObserver.addOnWindowFocusChangeListener(listener)
            onDispose {
                if (view.viewTreeObserver.isAlive)
                    view.viewTreeObserver.removeOnWindowFocusChangeListener(listener)
            }
        }
        val resumed = lifecycleResumed && focused
        val sensor = rememberSatelliteOrientation(resumed && (scene == "Guide" || scene == "Align"))
        val source = pointingOrientationOwner()
        val scope = rememberCoroutineScope()
        val haptics = remember(context) { AndroidPointingHaptics(context) }
        var measuring by remember { mutableStateOf(false) }
        var countdown by remember { mutableStateOf<Int?>(null) }
        val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
        var saving by remember { mutableStateOf(false) }
        var message by remember { mutableStateOf<String?>(null) }
        var now by remember { mutableStateOf(Instant.now()) }
        var mono by remember { mutableLongStateOf(SystemClock.elapsedRealtimeNanos()) }
        val binding by
            produceState<String?>(null, context) {
                try {
                    value = withContext(Dispatchers.IO) { pointingDeviceBinding(context) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    message =
                        "Calibration unavailable: ${e.message ?: "cannot save phone identity"}"
                }
            }
        val settings = data.pointing ?: PointingSettings()
        val stored = settings.calibration
        val confirmed = stored == null || stored.confirmedOn(binding)
        val calibration = stored?.takeIf { confirmed } ?: PointingCalibration()
        val site = data.observer
        val declination =
            remember(site, now.epochSecond / 60) {
                site?.let {
                    GeomagneticField(
                            it.latitude.toFloat(),
                            it.longitude.toFloat(),
                            it.altitudeM.toFloat(),
                            now.toEpochMilli(),
                        )
                        .declination
                        .toDouble()
                } ?: 0.0
            }
        val track =
            rememberPointingTrack(entry, data, selected, selectedAos, resumed && scene == "Guide")
        val direction = track.target?.direction
        // The 20 Hz tick also ages a stopped sensor. Evaluate against a fresh clock when a
        // faster sensor/target update recomposes between ticks; that update is not "future" data.
        val evaluationNanos =
            remember(mono, sensor, track, resumed) { SystemClock.elapsedRealtimeNanos() }
        val result =
            sensor.pose?.let { p ->
                direction?.let { pointingError(p.rotation, declination, calibration, it) }
            } ?: PointingResult(problem = "Waiting for orientation")
        val gate = remember { PointingGate() }
        val guidance =
            gate.update(
                result,
                direction,
                resumed &&
                    scene == "Guide" &&
                    sensor.pose?.fresh(evaluationNanos) == true &&
                    track.problem == null &&
                    evaluationNanos >= track.computedNanos &&
                    evaluationNanos - track.computedNanos <= 1_000_000_000L,
                settings.thresholdDegrees,
            )
        val latestGuidance by rememberUpdatedState(guidance)
        val latestSensor by rememberUpdatedState(sensor)
        val activity = context.pointingActivity()
        val window = (view.parent as? DialogWindowProvider)?.window ?: activity?.window
        DisposableEffect(activity, window, resumed) {
            val lease =
                if (activity != null && window != null) PointingWindowLease(activity, window)
                else null
            if (resumed) lease?.activate()
            onDispose {
                lease?.close()
                if (!saving) job?.cancel()
                haptics.cancel("window lease cleanup")
            }
        }
        LaunchedEffect(resumed) {
            if (resumed)
                while (isActive) {
                    now = Instant.now()
                    mono = SystemClock.elapsedRealtimeNanos()
                    delay(50)
                }
        }
        LaunchedEffect(scene, resumed) {
            if ((!resumed && !saving) || scene != "Align") {
                job?.cancel()
                measuring = false
            }
        }
        DisposableEffect(refId, landmarkAz, site) { onDispose { job?.cancel() } }
        DisposableEffect(haptics) {
            onDispose {
                haptics.dispose()
                job?.cancel()
            }
        }
        LaunchedEffect(scene, resumed, guidance.valid) {
            if (scene != "Guide" || !resumed || !guidance.valid) haptics.cancel("guidance state")
        }
        LaunchedEffect(settings.haptics, resumed, scene) {
            try {
                if (settings.haptics && resumed && scene == "Guide")
                    while (isActive) {
                        val g = latestGuidance
                        if (g.valid) haptics.pulse(g.onTarget)
                        else haptics.cancel("invalid guidance")
                        delay(
                            if (!g.valid) 300
                            else if (g.onTarget) 1500
                            else (250 + minOf(1500.0, (g.total ?: 180.0) * 12)).toLong()
                        )
                    }
            } finally {
                haptics.cancel("guidance effect finally")
            }
        }
        val config = LocalConfiguration.current
        val rotation = view.display?.rotation ?: Surface.ROTATION_0
        val naturalLandscape =
            (rotation in listOf(Surface.ROTATION_0, Surface.ROTATION_180)) ==
                (config.orientation == Configuration.ORIENTATION_LANDSCAPE)
        fun write(update: (PointingSettings) -> PointingSettings) {
            scope.launch {
                runCatching { repository.updatePointing(update) }.onFailure { message = it.message }
            }
        }
        fun referenceAt(
            time: Instant,
            id: String? = refId,
            landmark: Double? = landmarkAz,
            observer: Observer? = site,
        ): CalibrationReference? =
            observer?.let { o ->
                if (id == "landmark") landmark?.let { CalibrationReference(it, null) }
                else
                    id?.let { id ->
                        runCatching { ReferenceSky.position(id, time, o).direction }
                            .getOrNull()
                            ?.let { CalibrationReference(it.azimuth, it.elevation) }
                    }
            }
        fun measure() {
            if (measuring || !resumed || scene != "Align") return
            val targetId = refId
            val targetName = refName
            val targetLandmark = landmarkAz
            val targetObserver = site
            val mountPitch = pitch
            val previousPitch = calibration.pitchDegrees
            val headingDeclination = declination
            val deviceBinding = binding
            val startDelay = calibrationDelay
            measuring = true
            message = null
            job =
                scope.launch {
                    try {
                        awaitPointingCalibrationDelay(startDelay) { countdown = it }
                        check(
                            source.state.value.pose?.usable(SystemClock.elapsedRealtimeNanos()) ==
                                true
                        ) {
                            "Compass accuracy is low or orientation is stale; try again"
                        }
                        val begin = SystemClock.elapsedRealtimeNanos()
                        val utc = Instant.now()
                        val samples = ArrayList<PointingPose>(50)
                        while (
                            SystemClock.elapsedRealtimeNanos() - begin < 2_800_000_000L &&
                                (samples.size < 30 ||
                                    samples.last().timestampNanos - samples.first().timestampNanos <
                                        1_200_000_000L)
                        ) {
                            val p = source.state.value.pose
                            if (
                                p != null &&
                                    p.timestampNanos >= begin &&
                                    samples.lastOrNull()?.timestampNanos != p.timestampNanos
                            )
                                samples.add(p)
                            delay(40)
                        }
                        val end = SystemClock.elapsedRealtimeNanos()
                        check(
                            abs(
                                Duration.between(utc.plusNanos(end - begin), Instant.now())
                                    .toMillis()
                            ) < 1000
                        ) {
                            "Clock changed; try again"
                        }
                        val mid =
                            utc.plusNanos(
                                if (samples.isNotEmpty())
                                    (samples.first().timestampNanos +
                                        samples.last().timestampNanos) / 2 - begin
                                else (end - begin) / 2
                            )
                        val reference =
                            withContext(Dispatchers.Default) {
                                referenceAt(mid, targetId, targetLandmark, targetObserver)
                            } ?: error("Reference unavailable")
                        val measurement =
                            withContext(Dispatchers.Default) {
                                PointingCalibrationSolver.measure(
                                    samples,
                                    end,
                                    headingDeclination,
                                    reference,
                                    mountPitch,
                                    previousPitch,
                                )
                            }
                        check(measurement.problem == null) { measurement.problem.orEmpty() }
                        val saved =
                            PointingCalibration(
                                headingDegrees = measurement.heading,
                                pitchDegrees = measurement.pitch,
                                sourceId = checkNotNull(targetId),
                                sourceName = targetName,
                                timeUtc = mid.toString(),
                                observer = targetObserver,
                                deviceBinding = checkNotNull(deviceBinding),
                            )
                        currentCoroutineContext().ensureActive()
                        saving = true
                        savePointingCalibration(
                            startDelay,
                            {
                                lifecycle.currentState.isAtLeast(
                                    androidx.lifecycle.Lifecycle.State.RESUMED
                                )
                            },
                            haptics::calibrationComplete,
                        ) {
                            repository.commitPointingCalibration(measurement, saved)
                        }
                        message = "Calibration saved"
                        scene = "Guide"
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        message = e.message ?: "Calibration failed"
                    } finally {
                        countdown = null
                        saving = false
                        measuring = false
                    }
                }
        }
        val pageScroll = rememberScrollState()
        MaterialTheme {
            Surface(
                Modifier.fillMaxSize().testTag("antenna-pointing"),
                color = MaterialTheme.colorScheme.surface,
            ) {
                Column(
                    Modifier.fillMaxSize()
                        .safeDrawingPadding()
                        .padding(16.dp)
                        .then(
                            if (scene == "Align") Modifier else Modifier.verticalScroll(pageScroll)
                        ),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Row {
                        Text(
                            entry?.name ?: "Point antenna",
                            Modifier.weight(1f),
                            style = MaterialTheme.typography.titleLarge,
                        )
                        TextButton(
                            onClick = {
                                job?.cancel()
                                measuring = false
                                back()
                            }
                        ) {
                            Text(if (scene == "Guide") "Close" else "Back")
                        }
                    }
                    message?.let { Text(it, color = MaterialTheme.colorScheme.primary) }
                    when (scene) {
                        "Guide" -> {
                            Text("Point antenna", style = MaterialTheme.typography.titleMedium)
                            track.problem?.let { Text(it) }
                            track.target?.let { t ->
                                Text(
                                    when (t.phase) {
                                        PointingPhase.BEFORE ->
                                            "Horizon AOS in ${Duration.between(now,t.aos).seconds.coerceAtLeast(0)/60}m ${Duration.between(now,t.aos).seconds.coerceAtLeast(0)%60}s"
                                        PointingPhase.DURING -> "Pass in progress"
                                        PointingPhase.ENDED -> "Pass ended"
                                    }
                                )
                                t.direction?.let {
                                    Text(
                                        "Target %.1f° az · %.1f° el"
                                            .format(it.azimuth, it.elevation)
                                    )
                                }
                                if (t.phase == PointingPhase.ENDED)
                                    track.next?.let { next ->
                                        Button(
                                            onClick = { selectedAos = next.horizonRise?.toString() }
                                        ) {
                                            Text("Next pass · ${satelliteTime(next.horizonRise)}")
                                        }
                                    }
                            }
                            PointingCrosshair(
                                guidance,
                                sensor.pose,
                                declination,
                                calibration,
                                track.target?.future.orEmpty(),
                            )
                            Text(
                                if (!guidance.valid) "Guidance unavailable"
                                else if (guidance.onTarget) "✓ On target"
                                else
                                    buildString {
                                        guidance.right?.let {
                                            append(if (it >= 0) "→ " else "← ")
                                            append("%.0f° · ".format(abs(it)))
                                        }
                                        guidance.up?.let {
                                            append(if (it >= 0) "↑ " else "↓ ")
                                            append("%.0f°".format(abs(it)))
                                        }
                                    },
                                style = MaterialTheme.typography.headlineMedium,
                            )
                            if (guidance.zenith && guidance.valid)
                                Text("Elevation guidance only near zenith")
                            guidance.total?.let { Text("Total error %.1f°".format(it)) }
                            PointingSensorLabel(latestSensor, evaluationNanos)
                            if (stored == null) Text("Not calibrated")
                            else {
                                val age =
                                    Duration.between(Instant.parse(stored.timeUtc), now)
                                        .toDays()
                                        .coerceAtLeast(0)
                                Text(
                                    "${if(!confirmed) "Unconfirmed: " else ""}${stored.sourceName} · calibrated ${age}d ago"
                                )
                                if (!confirmed) {
                                    Text(
                                        "Calibration came from another installation. Recheck this mounting before using it."
                                    )
                                    TextButton(
                                        enabled = binding != null,
                                        onClick = {
                                            write {
                                                it.copy(
                                                    calibration =
                                                        stored.copy(
                                                            deviceBinding = checkNotNull(binding)
                                                        )
                                                )
                                            }
                                        },
                                    ) {
                                        Text("Confirm on this phone")
                                    }
                                }
                            }
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(
                                    onClick = {
                                        message = null
                                        scene = "References"
                                    },
                                    enabled = site != null && ReferenceSky.supported(now),
                                ) {
                                    Text("Calibrate")
                                }
                                TextButton(
                                    onClick = { write { it.copy(calibration = null) } },
                                    enabled = stored != null,
                                ) {
                                    Text("Reset")
                                }
                            }
                            Text(
                                "On target: %.0f° total error (2–30°)"
                                    .format(settings.thresholdDegrees)
                            )
                            var threshold by
                                remember(settings.thresholdDegrees) {
                                    mutableFloatStateOf(settings.thresholdDegrees.toFloat())
                                }
                            Slider(
                                threshold,
                                { threshold = it },
                                onValueChangeFinished = {
                                    write { it.copy(thresholdDegrees = threshold.toDouble()) }
                                },
                                valueRange = 2f..30f,
                            )
                            Text(
                                "This threshold is guidance, not your antenna's measured beamwidth.",
                                style = MaterialTheme.typography.bodySmall,
                            )
                            Row {
                                Switch(
                                    settings.haptics,
                                    { enabled -> write { it.copy(haptics = enabled) } },
                                )
                                Text("Haptics", Modifier.padding(start = 8.dp, top = 12.dp))
                            }
                            if (naturalLandscape)
                                Text(
                                    "Natural-landscape device: use its natural top edge (+Y), not the rotated screen top."
                                )
                            PointingHelp()
                        }
                        "References" ->
                            PointingReferenceList(
                                site,
                                now,
                                { r ->
                                    refId = r.id
                                    refName = r.name
                                    pitch = false
                                    message = null
                                    scene = "Align"
                                },
                                { scene = "Landmark" },
                            )
                        "Landmark" ->
                            PointingLandmarkPage(site) { point ->
                                landmarkAz = point.azimuth
                                refId = "landmark"
                                refName = "Map landmark"
                                pitch = false
                                message = null
                                scene = "Align"
                            }
                        "Align" -> {
                            val ref =
                                remember(refId, landmarkAz, now.epochSecond, site) {
                                    referenceAt(now)
                                }
                            PointingAlignmentPage(
                                referenceName = refName,
                                referenceId = refId,
                                reference = ref,
                                sensor = sensor,
                                nowNanos = evaluationNanos,
                                pitch = pitch,
                                onPitch = { pitch = it },
                                delaySeconds = calibrationDelay,
                                onDelay = { calibrationDelay = it },
                                busy = measuring,
                                saving = saving,
                                countdown = countdown,
                                canMeasure =
                                    resumed &&
                                        binding != null &&
                                        ref != null &&
                                        sensor.pose?.usable(evaluationNanos) == true &&
                                        (ref.elevation?.let { it in 10.0..75.0 } ?: true),
                                onMeasure = ::measure,
                                onCancel = {
                                    job?.cancel()
                                    message = "Calibration cancelled"
                                },
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun PointingSensorLabel(sensor: SatelliteOrientation, now: Long) {
    Text(
        when {
            !sensor.available -> "Rotation-vector compass unavailable"
            sensor.pose == null -> "Waiting for orientation"
            !sensor.pose.fresh(now) -> "Orientation stale"
            sensor.pose.accuracy < 2 ->
                "Low compass accuracy — guidance may be inaccurate. Move phone in figure-8."
            sensor.pose.accuracy >= 3 -> "Compass quality: high"
            else -> "Compass quality: medium"
        }
    )
    sensor.headingAccuracyDegrees?.let {
        Text(
            "Sensor-estimated heading accuracy ±%.1f°".format(it),
            style = MaterialTheme.typography.bodySmall,
        )
    }
}

@Composable
private fun PointingCrosshair(
    g: Guidance,
    pose: PointingPose?,
    declination: Double,
    calibration: PointingCalibration,
    future: List<AzEl>,
) {
    val colors = selectedSignalColors()
    val grid = MaterialTheme.colorScheme.outline
    val color = if (g.onTarget) Color(SpectrumTrace.GREEN.argb) else Color(colors.markerArgb)
    Canvas(Modifier.fillMaxWidth().height(240.dp)) {
        val center = Offset(size.width / 2, size.height / 2)
        val radius = min(size.width, size.height) / 2 - 16.dp.toPx()
        drawCircle(grid, radius, center, style = Stroke(1.dp.toPx()))
        drawLine(grid, center - Offset(radius, 0f), center + Offset(radius, 0f))
        drawLine(grid, center - Offset(0f, radius), center + Offset(0f, radius))
        fun point(right: Double?, up: Double?): Offset {
            var x = (right ?: 0.0) / 30
            var y = -(up ?: 0.0) / 30
            val len = hypot(x, y)
            if (len > 1) {
                x /= len
                y /= len
            }
            return center + Offset((x * radius).toFloat(), (y * radius).toFloat())
        }
        if (g.valid && pose != null) {
            future.forEach { t ->
                val r = pointingError(pose.rotation, declination, calibration, t)
                drawCircle(
                    Color(colors.spectrumArgb),
                    3.dp.toPx(),
                    point(if (g.zenith) null else r.rightDegrees, r.upDegrees),
                )
            }
            drawCircle(color, 7.dp.toPx(), point(g.right, g.up))
        }
    }
    Text(
        "±30° view · out-of-range target stays at the edge",
        style = MaterialTheme.typography.bodySmall,
    )
}

@Composable
private fun PointingHelp() {
    Text(
        "Mount screen-up, natural top edge toward the antenna front. Avoid magnetic/MagSafe mounts; keep radio, dongle and metal away where practical. Calibrate in the intended arrangement. If needed, remove the phone, make a figure-8 away from the assembly, remount and recheck. An offset cannot remove changing magnetic interference.",
        style = MaterialTheme.typography.bodySmall,
    )
}

@Composable
internal fun PointAntennaAction(onPoint: () -> Unit) {
    Button(onClick = onPoint) { Text("Point antenna") }
}
