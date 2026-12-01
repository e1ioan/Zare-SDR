package dev.carpathian.sdr

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.edit
import androidx.core.net.toUri
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.withResumed
import dev.carpathian.sdr.channels.*
import dev.carpathian.sdr.core.*
import dev.carpathian.sdr.library.*
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalLayoutApi::class)
class MainActivity : ComponentActivity() {
    private var backupSuspended = false
    private var recoveredConfiguration = false
    private val backupTools =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val revision =
                getSharedPreferences("radio", 0).getString("configurationRestoreRevision", "")
            if (
                result.resultCode == Activity.RESULT_OK ||
                    (radio.loadedConfigurationRevision != null &&
                        revision != radio.loadedConfigurationRevision)
            ) {
                recreate()
            } else backupSuspended = false
        }
    private var volumeTune: ((Long) -> Unit)? = null

    override fun onKeyDown(keyCode: Int, event: android.view.KeyEvent): Boolean {
        if (
            getSharedPreferences("radio", 0).getBoolean("volumeKeysTune", false) &&
                (keyCode == android.view.KeyEvent.KEYCODE_VOLUME_UP ||
                    keyCode == android.view.KeyEvent.KEYCODE_VOLUME_DOWN) &&
                volumeTune != null
        ) {
            volumeTune?.invoke(if (keyCode == android.view.KeyEvent.KEYCODE_VOLUME_UP) 1 else -1)
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    private val radio
        get() = RadioService.radio

    private lateinit var usb: UsbDiscovery
    private var usbInventory by mutableStateOf(UsbInventory())
    private var launchingDriver by mutableStateOf(false)
    private var pending: RadioConfig? = null
    private var satelliteStartup: SatelliteReceiverStart? = null
    private var externalDriverRequest: RadioConfig? = null
    private var exactStartupRate = false
    private var startupOffset: Int? = null
    private var rspPreparation: kotlinx.coroutines.Job? = null
    private var startupError by mutableStateOf<String?>(null)
    private var startupRateAction by mutableStateOf<Pair<String, () -> Unit>?>(null)
    private var port = 0
    private val audioDirectory
        get() = File(filesDir, "audio")

    private val iqDirectory
        get() = File(filesDir, "iq")

    private val library
        get() = LibraryRepository.get(this)

    private val mediaFiles = ActivityMediaFiles(this)
    private var audioActionStatus by mediaFiles::audioActionStatus
    private var requestedDestination by mutableStateOf<String?>(null)
    private var noticesBlocked by mutableStateOf(false)
    private var openRecordingsRequested by mutableStateOf(false)
    private var exportRecordingId by mediaFiles::exportRecordingId
    private var exportDecodedId by mediaFiles::exportDecodedId
    private val decoded
        get() = DecodedStore.get(this)

    private val saveDecoded = mediaFiles.saveDecoded()
    private var fileBusy by mediaFiles::fileBusy
    private val notificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            radio.log("Notification permission granted=$granted")
            noticesBlocked = PlaybackNotice.blocked(this)
            if (granted) RadioService.refreshNotice(this)
        }

    private fun enablePlaybackNotice() {
        if (
            Build.VERSION.SDK_INT >= 33 &&
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
                    PackageManager.PERMISSION_GRANTED &&
                shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS)
        )
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        else startActivity(PlaybackNotice.settings(this))
    }

    private fun applyFullscreen() {
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        // The receiver header uses the camera strip: status icons must stay hidden.
        controller.hide(WindowInsetsCompat.Type.statusBars())
        if (getSharedPreferences("radio", MODE_PRIVATE).getBoolean("fullscreen", true))
            controller.hide(WindowInsetsCompat.Type.navigationBars())
        else controller.show(WindowInsetsCompat.Type.navigationBars())
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) applyFullscreen()
    }

    private suspend fun refreshLibrary() {
        library.refresh()
    }

    private val importAudio = mediaFiles.importAudio()
    private val saveRecording = mediaFiles.saveRecording()
    private val openIq = mediaFiles.openIq()
    private val driver =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val config = externalDriverRequest
            externalDriverRequest = null
            if (config == null || pending !== config) {
                radio.log("DRIVER result ignored: no pending start")
                return@registerForActivityResult
            }
            launchingDriver = false
            pending = null
            if (result.resultCode == Activity.RESULT_OK) {
                val commands = result.data?.getIntArrayExtra("supportedTcpCommands")?.toSet()
                radio.log(
                    "DRIVER result OK; commands=${commands?.sorted() ?: "legacy unspecified"}"
                )
                // Launch the playback service only once the returned Activity is resumed.
                lifecycleScope.launch {
                    lifecycle.withResumed {
                        startReceiver(RtlTcpSource(port, commands), config, false)
                    }
                }
            } else {
                val code = result.data?.getIntExtra("detailed_exception_code", Int.MIN_VALUE)
                val reason =
                    result.data?.getIntExtra("marto.rtl_tcp_andro.RtlTcpExceptionId", Int.MIN_VALUE)
                radio.log("DRIVER failed code=$code reason=$reason port=$port")
                showStartError(
                    "Driver failed/cancelled: ${result.data?.getStringExtra("detailed_exception_message") ?: "No device opened"}\n\nOpen Driver settings, force stop SDR Driver, reconnect the receiver and try again."
                )
            }
        }
    private val saveLog =
        registerForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
            if (uri != null)
                try {
                    (contentResolver.openOutputStream(uri)
                            ?: error("Document provider did not open the file"))
                        .bufferedWriter()
                        .use { it.write(radio.exportLog()) }
                    radio.message("Diagnostic log saved")
                } catch (e: Exception) {
                    radio.message("Cannot save log: ${e.message}")
                }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        lifecycle.addObserver(SpectrogramTextNotices)
        SpectrogramTextNotices.accept(radio.textMonitor, intent)
        SatelliteNavigation.accept(intent)
        lifecycleScope.launch {
            try {
                val recovered =
                    withContext(Dispatchers.IO) { BackupStore(applicationContext).recover() }
                recoveredConfiguration = recovered
                initializeActivity(savedInstanceState)
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                setContent {
                    MaterialTheme {
                        Surface {
                            Column(Modifier.padding(24.dp)) {
                                Text("Could not finish configuration restore: ${e.message}")
                                TextButton(onClick = { recreate() }) { Text("Retry") }
                            }
                        }
                    }
                }
            }
        }
    }

    private fun initializeActivity(savedInstanceState: Bundle?) {
        val prefs = getSharedPreferences("radio", MODE_PRIVATE)
        DisplayPreferences.initializeFocusContext(prefs)
        enableEdgeToEdge()
        if (Build.VERSION.SDK_INT >= 28)
            window.attributes =
                window.attributes.apply {
                    layoutInDisplayCutoutMode =
                        if (Build.VERSION.SDK_INT >= 30)
                            WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                        else WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
        applyFullscreen()
        requestedDestination = intent.getStringExtra(PlaybackNotice.DESTINATION)
        openRecordingsRequested = intent.getBooleanExtra("openRecordings", false)
        volumeControlStream = AudioManager.STREAM_MUSIC
        if (
            savedInstanceState?.getBoolean("driverPending") == true &&
                !getSharedPreferences("usbBackend", MODE_PRIVATE).getBoolean("builtIn", true)
        ) {
            pending =
                RadioConfig(
                    savedInstanceState.getLong("pendingFrequency"),
                    savedInstanceState.getInt("pendingRate"),
                    savedInstanceState.getInt("pendingGain", -1).takeIf { it >= 0 },
                )
            port = savedInstanceState.getInt("pendingPort", 14423)
            exactStartupRate = savedInstanceState.getBoolean("exactStartupRate")
            if (savedInstanceState.containsKey("startupOffset"))
                startupOffset = savedInstanceState.getInt("startupOffset")
            externalDriverRequest = pending
            launchingDriver = true
        }
        usb =
            UsbDiscovery(this, { usbInventory = usb.inventory() }) { message, _ ->
                // The service owns detach handling even when no Activity exists.
                radio.message(message)
                radio.log("USB inventory: ${usb.diagnosticInventory()}")
            }
        usb.register()
        usbInventory = usb.inventory()
        radio.log("USB inventory: ${usb.diagnosticInventory()}")
        val editableBands = EditableBands(prefs)
        if (
            Build.VERSION.SDK_INT >= 33 &&
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
                    PackageManager.PERMISSION_GRANTED &&
                !prefs.getBoolean("notificationsAsked", false)
        ) {
            prefs.edit { putBoolean("notificationsAsked", true) }
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        val sessionStore = LastRadioSession(prefs)
        val restored = sessionStore.read()
        val revision = prefs.getString("configurationRestoreRevision", "")
        val configurationRestored =
            !radio.state.value.running &&
                !RadioService.player.state.value.active &&
                (recoveredConfiguration ||
                    (radio.loadedConfigurationRevision != null &&
                        revision != radio.loadedConfigurationRevision))
        radio.loadedConfigurationRevision = revision
        if (configurationRestored) RadioService.selection.resetRestoration()
        radio.acars.restore(this, configurationRestored)
        radio.restoreOnce(
            restored.preset,
            RadioService.player.state.value.active,
            configurationRestored,
        )
        radio.dmr.restore(this)
        RadioService.selection.restore(
            this,
            if (radio.state.value.running) radio.state.value.decoderTuning()
            else restored.preset.decoderTuning(),
        )
        library // Process-lifetime index watcher also sees finalizations while UI is backgrounded.
        setContent {
            var iqCaptureSeconds by rememberSaveable {
                mutableIntStateOf(ReferenceIq.DEFAULT_DURATION_SECONDS)
            }
            val state by radio.state.collectAsStateWithLifecycle()
            val scanSession by RadioService.scanner.state.collectAsStateWithLifecycle()
            val entryRange =
                if (state.running) state.tuningRangeHz else FrequencyInput.RADIO_RANGE_HZ
            fun parseRadioFrequency(text: String) = FrequencyInput.parseMhz(text, entryRange)
            val wav by RadioService.player.state.collectAsStateWithLifecycle()
            val rds by radio.rds.state.collectAsStateWithLifecycle()
            val activeDecoder by RadioService.selection.active.collectAsStateWithLifecycle()
            val decoderStatus = activeDecoderStatus(activeDecoder, radio, rds.status)
            LaunchedEffect(state.recordingStatus, state.captureStatus) { refreshLibrary() }
            var frequency by remember {
                mutableStateOf(
                    "%.6f"
                        .format(
                            Locale.US,
                            (if (state.running) state.config.frequencyHz + state.channelOffsetHz
                            else restored.preset.radio.frequencyHz) / 1e6,
                        )
                )
            }
            var rate by remember {
                mutableIntStateOf(
                    if (state.usesCu8Controls) state.config.sampleRate
                    else restored.preset.radio.sampleRate
                )
            }
            var manual by remember {
                mutableStateOf(
                    if (state.usesCu8Controls) state.config.gainIndex != null
                    else restored.preset.radio.gainIndex != null
                )
            }
            var gain by remember {
                mutableStateOf(
                    (if (state.usesCu8Controls) state.config.gainIndex ?: 14
                        else restored.preset.radio.gainIndex ?: 14)
                        .toString()
                )
            }
            var zoom by remember { mutableFloatStateOf(restored.preset.zoom) }
            var desiredFrequency by remember {
                mutableLongStateOf(state.config.frequencyHz + state.channelOffsetHz)
            }
            val viewport =
                FrequencyViewport(
                    zoom,
                    0.5f + state.channelOffsetHz.toFloat() / state.config.sampleRate,
                )
            LaunchedEffect(state.running, state.config.sampleRate, state.sourceCapabilities?.name) {
                if (state.running) {
                    rate = state.config.sampleRate
                    state.sourceCapabilities?.let { capabilities ->
                        ReceiverStartPreferences(
                                getSharedPreferences("receiver-start", MODE_PRIVATE)
                            )
                            .remember(capabilities, state.config)
                    }
                    if (state.usesCu8Controls) prefs.edit { putInt("rate", rate) }
                }
            }
            LaunchedEffect(state.config.frequencyHz, state.channelOffsetHz) {
                if (state.running) {
                    if (state.replay)
                        desiredFrequency = state.config.frequencyHz + state.channelOffsetHz
                    frequency =
                        "%.6f"
                            .format(
                                Locale.US,
                                (state.config.frequencyHz + state.channelOffsetHz) / 1e6,
                            )
                    prefs.edit { putString("frequency", frequency) }
                }
            }
            fun configureReceiver(value: ReceiverSettings) =
                radio.configureUserReceiver(value, prefs)
            var squelchDraft by
                remember(state.receiver.squelchDbfs) {
                    mutableFloatStateOf(state.receiver.squelchDbfs.toFloat())
                }
            var autoLevel by remember { mutableStateOf(restored.autoLevel) }
            var displayRange by remember { mutableFloatStateOf(restored.range) }
            var snapTaps by remember { mutableStateOf(restored.snap) }
            var quickRf by remember { mutableStateOf(false) }
            var floor by remember { mutableFloatStateOf(restored.preset.floor) }
            var smoothing by remember { mutableStateOf(restored.preset.smoothing) }
            var fullscreen by remember { mutableStateOf(prefs.getBoolean("fullscreen", true)) }
            val channelOrder = remember { ChannelOrderPreferences(prefs) }
            val spectrumZones = remember { ZoneSpectrumVisibility(prefs) }
            val channelRepository = remember {
                ChannelRepository(ChannelDatabase.get(this@MainActivity))
            }
            val catalog by channelRepository.catalog.collectAsStateWithLifecycle(ChannelCatalog())
            var catalogError by remember { mutableStateOf<String?>(null) }
            LaunchedEffect(Unit) {
                try {
                    val raw = prefs.getString("stationsV1", null)
                    val migrated =
                        LegacyChannelMigration.read(
                            raw,
                            prefs.getStringSet("savedFrequencies", emptySet()).orEmpty(),
                        )
                    channelRepository.initialize(migrated.stations, raw, migrated.warning)
                    catalogError = channelRepository.warning()
                } catch (e: Exception) {
                    catalogError = "Cannot open channel library: ${e.message}"
                }
            }
            val spectrumChannels =
                remember(catalog.channels, catalog.links, spectrumZones.hidden) {
                    ZoneSpectrumVisibility.channels(catalog, spectrumZones.hidden)
                }
            var screenHistory by remember { mutableStateOf(listOf("Radio")) }
            val destination = ScreenHistory.sanitize(screenHistory).last()
            fun navigate(target: String) {
                screenHistory = ScreenHistory.push(screenHistory, target)
            }
            val satelliteOpening by SatelliteNavigation.request.collectAsStateWithLifecycle()
            LaunchedEffect(satelliteOpening?.serial) {
                if (satelliteOpening != null) navigate("Satellites")
            }
            BackHandler { screenHistory = ScreenHistory.back(screenHistory) }
            var selectedZone by remember { mutableStateOf(restored.zone) }
            var activeChannel by remember { mutableStateOf(restored.channel) }
            var editingChannel by remember { mutableStateOf<Channel?>(null) }
            var cloningChannel by remember { mutableStateOf(false) }
            var editingZones by remember { mutableStateOf<Set<String>>(emptySet()) }
            LaunchedEffect(catalog.ready, catalog.zones) {
                if (
                    catalog.ready &&
                        selectedZone != null &&
                        selectedZone != "favorites" &&
                        catalog.zones.none { it.id == selectedZone }
                )
                    selectedZone = null
            }
            var stepHz by remember { mutableLongStateOf(restored.preset.step) }
            var fine by remember { mutableStateOf(prefs.getBoolean("fineDrag", false)) }
            val tuningGestureMemory = remember { TuningGestureMemory() }
            val bandMemories = editableBands.memories
            var preferredBandId by rememberSaveable { mutableStateOf<String?>(null) }
            var bandRestoreTarget by remember { mutableStateOf<StationPreset?>(null) }
            var pendingView by remember { mutableStateOf<StationPreset?>(null) }
            fun applyView(p: StationPreset) {
                fine = false
                prefs.edit { putBoolean("fineDrag", false) }
                zoom = p.zoom
                floor = p.floor
                smoothing = p.smoothing
                stepHz = p.step
                radio.setVolume(p.volume)
                radio.setMuted(p.muted)
                // User lock is independent of presets; only cold restore or the hold control
                // changes it.
            }
            LaunchedEffect(state.running) {
                desiredFrequency = state.config.frequencyHz + state.channelOffsetHz
                if (state.running) {
                    val p = pendingView
                    if (p != null) {
                        applyView(p)
                        pendingView = null
                    } else if (state.replay && !DisplayPreferences.focusContext(prefs))
                        zoom = CenteredTuning.fitZoom(zoom, state.channelOffsetHz, state.config.sampleRate)
                }
            }
            val resumePreset =
                StationPreset(
                    "last",
                    "Last session",
                    state.savedRadioConfig(
                        if (state.running) state.config.frequencyHz + state.channelOffsetHz
                        else
                            runCatching { parseRadioFrequency(frequency) }
                                .getOrDefault(restored.preset.radio.frequencyHz),
                        rate,
                        if (manual) gain.toIntOrNull() ?: 14 else null,
                    ),
                    state.receiver,
                    state.volume,
                    state.muted,
                    zoom,
                    floor,
                    smoothing,
                    stepHz,
                    state.tuningLocked,
                )
            val bands = editableBands.entries
            val stepBand = remember(bands, resumePreset.radio.frequencyHz, state.receiver.mode, preferredBandId) {
                KnownBands.match(bands, resumePreset.radio.frequencyHz, state.receiver.mode, preferredBandId)
            }
            // Changing the list is a settings action. Only crossing a band while tuning applies defaults.
            var appliedBandId by remember(bands) { mutableStateOf(stepBand?.id) }
            var previousStepBand by remember(bands) { mutableStateOf(stepBand?.id) }
            var previousStepMode by remember(bands) { mutableStateOf(state.receiver.mode) }
            LaunchedEffect(bands, stepBand?.id, state.receiver.mode) {
                if (
                    previousStepBand != stepBand?.id ||
                        previousStepMode != state.receiver.mode
                ) {
                    fine = false
                    prefs.edit { putBoolean("fineDrag", false) }
                    if (!scanSession.active && bandRestoreTarget == null && activeChannel == null) {
                        val remembered = stepBand?.let(bandMemories::read)?.preset
                        stepHz =
                            if (remembered?.receiver?.mode == state.receiver.mode) remembered.step
                            else
                                StepDefaults.forReceiver(
                                    resumePreset.radio.frequencyHz,
                                    state.receiver.mode,
                                )
                    }
                    previousStepBand = stepBand?.id
                    previousStepMode = state.receiver.mode
                }
            }
            val currentSession =
                SavedRadioSession(
                    resumePreset,
                    autoLevel,
                    displayRange,
                    snapTaps,
                    selectedZone,
                    activeChannel,
                    destination,
                )
            // Keep a newly visible band's prior memory until the user changes the receiver.
            val initialBands = remember { bands }
            var sessionAtBandEdit by remember(bands) {
                mutableStateOf(if (bands === initialBands) null else currentSession)
            }
            val bandRestored =
                bandRestoreTarget?.let { p ->
                    !launchingDriver &&
                        (if (state.running && state.rsp)
                            resumePreset.radio.frequencyHz == p.radio.frequencyHz
                        else resumePreset.radio == p.radio) &&
                        state.receiver == p.receiver
                } ?: true
            SideEffect {
                if (
                    !backupSuspended &&
                        bandRestored &&
                        previousStepBand == stepBand?.id &&
                        previousStepMode == state.receiver.mode &&
                        (!state.running || desiredFrequency == resumePreset.radio.frequencyHz)
                ) {
                    if (
                        !RadioService.scanner.state.value.active &&
                            !wav.active &&
                            RadioService.selection.snapshot()?.pcm != true
                    )
                        RadioService.selection.receiverChanged(
                            radio.state.value.activeOrDraftDecoderTuning {
                                resumePreset.decoderTuning(
                                    if (
                                        RadioService.selection.active.value == "ACARS" &&
                                            radio.acars.planId != "single"
                                    )
                                        radio.acars.preset.value.centerHz
                                    else resumePreset.radio.frequencyHz
                                )
                            }
                        )
                    sessionStore.update(currentSession)
                    if (sessionAtBandEdit != null && currentSession != sessionAtBandEdit)
                        sessionAtBandEdit = null
                    if (
                        !scanSession.active &&
                            currentSession != sessionAtBandEdit &&
                            appliedBandId == stepBand?.id &&
                            radio.satelliteIdentity == null &&
                            !state.rsp &&
                            (!state.running || (!state.replay && !state.simulated)) &&
                            !wav.active
                    )
                        bandMemories.remember(currentSession, stepBand)
                }
            }
            val explicitBandRestore = bandRestoreTarget != null
            LaunchedEffect(
                bands,
                stepBand?.id,
                desiredFrequency,
                resumePreset.radio.frequencyHz,
                explicitBandRestore,
                state.running,
            ) {
                if (RadioService.scanner.state.value.active) return@LaunchedEffect
                if (appliedBandId != stepBand?.id) {
                    if (
                        scanSession.active ||
                            explicitBandRestore ||
                            radio.satelliteIdentity != null ||
                            activeChannel != null ||
                            !state.running ||
                            state.replay ||
                            state.simulated ||
                            state.rsp ||
                            wav.active
                    ) {
                        appliedBandId = stepBand?.id
                    } else if (
                        !launchingDriver && desiredFrequency == resumePreset.radio.frequencyHz
                    ) {
                        appliedBandId = stepBand?.id
                        stepBand?.let { band ->
                            val saved =
                                try {
                                    band.tuningSession(
                                        currentSession,
                                        bandMemories.read(band),
                                        state.sourceCapabilities,
                                        manualFrequencyHz = resumePreset.radio.frequencyHz,
                                    )
                                } catch (e: IllegalArgumentException) {
                                    radio.message(e.message ?: "Cannot restore band settings")
                                    return@LaunchedEffect
                                }
                            val p = saved.preset
                            bandRestoreTarget = p
                            configureReceiver(p.receiver)
                            frequency = "%.6f".format(Locale.US, p.radio.frequencyHz / 1e6)
                            rate = p.radio.sampleRate
                            if (!state.running || state.sourceCapabilities?.gain is GainCapabilities.Indexed) {
                                manual = p.radio.gainIndex != null
                                gain = (p.radio.gainIndex ?: 14).toString()
                            }
                            autoLevel = saved.autoLevel
                            displayRange = saved.range
                            snapTaps = saved.snap
                            selectedZone = saved.zone
                            applyView(p)
                            if (
                                !state.rsp &&
                                    (state.config.sampleRate != p.radio.sampleRate ||
                                        state.config.gainIndex != p.radio.gainIndex)
                            ) {
                                radio.stop("Applying band settings")
                                pendingView = p
                                launchDriver(p.radio, exactRate = true)
                            }
                        }
                    }
                }
            }
            BandRestoreCompletion(
                bandRestoreTarget,
                bandRestored,
                launchingDriver,
                state.running,
                onComplete = {
                    desiredFrequency = it.radio.frequencyHz
                    bandRestoreTarget = null
                },
                onAbandon = { bandRestoreTarget = null },
            )
            DisposableEffect(sessionStore) {
                val observer =
                    androidx.lifecycle.LifecycleEventObserver { _, event ->
                        if (event == androidx.lifecycle.Lifecycle.Event.ON_STOP) {
                            if (!backupSuspended) {
                                sessionStore.flush()
                                bandMemories.flush()
                            }
                        }
                    }
                lifecycle.addObserver(observer)
                onDispose {
                    lifecycle.removeObserver(observer)
                    if (!backupSuspended) {
                        sessionStore.flush()
                        bandMemories.flush()
                    }
                }
            }
            val tuningUndo = remember { TuningUndo() }
            fun undoContext(): String {
                val current = radio.state.value
                return when {
                    current.replay -> "IQ-${current.sourceId}"
                    current.simulated -> "test-${current.sourceId}"
                    else -> "receiver"
                }
            }
            SideEffect { tuningUndo.bind(undoContext()) }
            fun tuningCheckpoint(): SavedRadioSession {
                val current = radio.state.value
                val p =
                    StationPreset(
                        "last",
                        "Last session",
                        RadioConfig(
                            if (current.running)
                                current.config.frequencyHz + current.channelOffsetHz
                            else parseRadioFrequency(frequency),
                            if (current.running) current.config.sampleRate else rate,
                            if (current.running && current.sourceCapabilities?.gain is GainCapabilities.Indexed)
                                current.config.gainIndex
                            else if (manual) gain.toIntOrNull() ?: 14 else null,
                        ),
                        current.receiver,
                        current.volume,
                        current.muted,
                        zoom,
                        floor,
                        smoothing,
                        stepHz,
                        current.tuningLocked,
                    )
                return SavedRadioSession(
                    p,
                    autoLevel,
                    displayRange,
                    snapTaps,
                    selectedZone,
                    activeChannel,
                    decoder = RadioService.selection.snapshot(),
                )
            }
            fun rememberTuning(gesture: Long? = null) {
                tuningUndo.bind(undoContext())
                val current = radio.state.value
                if (
                    !RadioService.player.state.value.active &&
                        bandRestoreTarget == null &&
                        (!current.running ||
                            desiredFrequency ==
                                current.config.frequencyHz + current.channelOffsetHz)
                )
                    tuningUndo.remember(tuningCheckpoint(), gesture)
            }
            fun select(hz: Long, recordUndo: Boolean = true) {
                if (!radio.userCommands.allows()) return
                if (state.tuningLocked || launchingDriver || fileBusy || !state.running) return
                val target = hz.coerceIn(state.tuningRangeHz)
                val actual = state.config.frequencyHz + state.channelOffsetHz
                if (
                    !state.replay &&
                        state.sourceCapabilities?.sampleRatesAt(target)?.let {
                            state.config.sampleRate !in it
                        } == true
                ) {
                    radio.message(
                        "Frequency unavailable at the current sample rate. Stop to change rate."
                    )
                    return
                }
                val offset = target - state.config.frequencyHz
                val fits = tuningFits(state, offset, zoom, DisplayPreferences.focusContext(prefs))
                if (!fits && (state.simulated || state.replay)) {
                    desiredFrequency = actual
                    radio.message("This source cannot acquire another frequency")
                    return
                }
                if (recordUndo && target != actual && desiredFrequency == actual) rememberTuning()
                if (target != actual) {
                    activeChannel = null
                    bandRestoreTarget = null
                }
                desiredFrequency = target
                radio.selectFrequency(target, !fits)
            }
            val tuningGestures =
                TuningGestureActions(
                    tuningGestureMemory,
                    snapshot = {
                        TuningGestureSnapshot(
                            state,
                            zoom,
                            fine,
                            stepHz,
                            desiredFrequency,
                            launchingDriver || fileBusy,
                            wav.active,
                            prefs.getBoolean("peakSnap", false),
                            snapTaps,
                            band = stepBand,
                            focusContext = DisplayPreferences.focusContext(prefs),
                        )
                    },
                    setZoom = { zoom = it },
                    checkpoint = { rememberTuning(it) },
                    select = { hz, record -> select(hz, record) },
                    haptic = {
                        window.decorView.performHapticFeedback(
                            android.view.HapticFeedbackConstants.CLOCK_TICK
                        )
                    },
                    now = { android.os.SystemClock.uptimeMillis() },
                )
            fun transform(factor: Float, pan: Float) = tuningGestures.transform(factor, pan)
            fun tune(offset: Int) = tuningGestures.tuneOffset(offset)
            fun digitTune(delta: Long) {
                if (!radio.userCommands.allows()) return
                if (state.tuningLocked || launchingDriver || fileBusy || wav.active) return
                if (state.running) select(desiredFrequency + delta)
                else {
                    rememberTuning()
                    val hz = (parseRadioFrequency(frequency) + delta).coerceIn(entryRange)
                    frequency = "%.6f".format(Locale.US, hz / 1e6)
                    prefs.edit { putString("frequency", frequency) }
                }
            }
            val quickHelp = remember {
                QuickHelpPreferences(getSharedPreferences("onboarding", MODE_PRIVATE))
            }
            var showWelcome by rememberSaveable { mutableStateOf(quickHelp.shouldShow()) }
            var panel by remember { mutableStateOf<String?>(null) }
            var recordingPanel by remember { mutableStateOf(false) }
            fun closeDecoderPanel() {
                recordingPanel = false
                panel = null
            }
            var rateActionLabel by remember { mutableStateOf("") }
            var rateAction by remember { mutableStateOf<Pair<Int, () -> Unit>?>(null) }
            var decoderError by remember { mutableStateOf<String?>(null) }
            LaunchedEffect(requestedDestination) {
                requestedDestination?.let {
                    if (it == "Radio" || it == "Library") navigate(it)
                    requestedDestination = null
                }
            }
            LaunchedEffect(openRecordingsRequested) {
                if (openRecordingsRequested) {
                    navigate("Library")
                    openRecordingsRequested = false
                }
            }
            var frequencyEntry by remember { mutableStateOf<String?>(null) }
            var entryKhz by remember { mutableStateOf(false) }
            SideEffect {
                volumeTune =
                    if (
                        destination == "Radio" &&
                            !state.tuningLocked &&
                            !wav.active &&
                            frequencyEntry == null &&
                            panel == null
                    )
                        ({ direction -> digitTune(direction * (if (fine) 1 else stepHz)) })
                    else null
            }
            var frequencyError by remember { mutableStateOf<String?>(null) }
            fun config(): RadioConfig? =
                if (!radio.userCommands.allows()) null
                else
                    try {
                        val hz = parseRadioFrequency(frequency)
                        RadioConfig(hz, rate, if (manual) gain.toInt() else null).also {
                            prefs.edit {
                                putString("frequency", frequency)
                                putInt("rate", rate)
                                putBoolean("rfManualV1", manual)
                                putInt("rfGainIndexV1", gain.toIntOrNull() ?: 14)
                            }
                        }
                    } catch (e: Exception) {
                        showStartError(e.message ?: "Invalid radio settings")
                        null
                    }
            KeepScreenOnWhileLive()
            ReceiverAppTheme {
                SpectrogramTextAlerts(radio.textMonitor)
                LiveImageRoot(Modifier.fillMaxSize()) {
                    val levels =
                        if (autoLevel) state.displayLevels
                        else DisplayLevels(floor, displayRange, state.displayLevels.noiseDb)
                    val gainLabel =
                        if (state.running && state.programmedControls.isNotEmpty()) "RF gain"
                        else if (state.running)
                            state.config.gainIndex?.let { "RF $it" } ?: "RF auto"
                        else if (manual) "RF $gain" else "RF auto"
                    if (quickRf)
                        RfQuickSheet(
                            state.copy(
                                config =
                                    if (state.running) state.config
                                    else
                                        RadioConfig(
                                            runCatching { parseRadioFrequency(frequency) }
                                                .getOrDefault(100000000),
                                            rate,
                                            if (manual) gain.toIntOrNull() ?: 14 else null,
                                        )
                            ),
                            fullscreen,
                            onDismiss = { quickRf = false },
                            onGain = { value ->
                                require(value == null || value in 0..1023) { "Invalid gain index" }
                                if (state.running) radio.requestGain(value)
                                manual = value != null
                                gain = (value ?: 14).toString()
                                prefs.edit {
                                    putBoolean("rfManualV1", manual)
                                    putInt("rfGainIndexV1", value ?: 14)
                                }
                            },
                            onIntegerControls = radio::requestRfControls,
                            onReceiver = { configureReceiver(it) },
                        )
                    val csv = rememberChannelCsvActions(catalog, channelRepository, fullscreen)
                    val canStart =
                        !state.tuningLocked &&
                            !state.running &&
                            !wav.active &&
                            !launchingDriver &&
                            !fileBusy
                    val channelHz = state.config.frequencyHz + state.channelOffsetHz
                    val source = receiverSourceLabel(state, wav.active, usbInventory)
                    val presetActions =
                        ReceiverPresetActions(
                            tune = { hz, force -> radio.selectFrequency(hz, force) },
                            applyView = { applyView(it) },
                            pending = { pendingView = it },
                            stop = { radio.stop(it) },
                            launch = { launchDriver(it, exactRate = true) },
                        )
                    fun currentPreset() =
                        currentReceiverPreset(
                            state,
                            if (state.running) channelHz else parseRadioFrequency(frequency),
                            rate,
                            manual,
                            gain,
                            zoom,
                            floor,
                            smoothing,
                            stepHz,
                        )
                    val readDecoderPreset = { currentPreset() }
                    val applyDecoderView: (StationPreset) -> Unit = { applyView(it) }
                    val decoderActions =
                        DecoderActions(
                            object : DecoderActionHost {
                                override val state
                                    get() = radio.state.value

                                override val capabilities
                                    get() = selectedReceiverCapabilities(this@MainActivity, state)

                                override fun offerRate(
                                    message: String,
                                    rate: Int?,
                                    centerHz: Long,
                                    apply: () -> Unit,
                                ) {
                                    rateAction = rate?.let { it to apply }
                                    rateActionLabel =
                                        rate
                                            ?.let { candidate ->
                                                capabilities
                                                    ?.modeFor(RadioConfig(centerHz, candidate))
                                                    ?.rateLabel() ?: formatIqRate(candidate)
                                            }
                                            .orEmpty()
                                    decoderError = message
                                }

                                override val wavSampleRate
                                    get() = RadioService.player.state.value.sampleRate

                                override val wavActive
                                    get() = RadioService.player.state.value.active

                                override val busy
                                    get() = launchingDriver || fileBusy

                                override val recordingOnly
                                    get() = recordingPanel

                                override fun currentPreset() = readDecoderPreset()

                                override fun remember() = rememberTuning()

                                override fun markRestore(p: StationPreset) {
                                    bandRestoreTarget = p
                                }

                                override fun prepare(
                                    p: StationPreset,
                                    clearChannel: Boolean,
                                    clearPending: Boolean,
                                ) {
                                    configureReceiver(p.receiver)
                                    frequency = "%.6f".format(Locale.US, p.radio.frequencyHz / 1e6)
                                    desiredFrequency = p.radio.frequencyHz
                                    rate = p.radio.sampleRate
                                    if (!state.running || state.sourceCapabilities?.gain is GainCapabilities.Indexed) {
                                        manual = p.radio.gainIndex != null
                                        gain = (p.radio.gainIndex ?: 14).toString()
                                    }
                                    if (clearChannel) activeChannel = null
                                    if (clearPending) pendingView = null
                                }

                                override fun restore(
                                    current: RadioState,
                                    p: StationPreset,
                                    reason: String,
                                ) = presetActions.restore(current, p, reason)

                                override fun chooseAcars(id: String) {
                                    radio.acars.choosePreset(id)
                                }

                                override fun stop(reason: String) = radio.stop(reason)

                                override fun applyView(p: StationPreset) = applyDecoderView(p)

                                override fun pending(p: StationPreset) {
                                    pendingView = p
                                }

                                override fun tuneAcarsChannel(offsetHz: Int) =
                                    radio.tuneChannel(offsetHz)

                                override fun launch(config: RadioConfig) =
                                    launchDriver(config, exactRate = true)

                                override fun launchAtOffset(config: RadioConfig, offset: Int) =
                                    launchDriver(config, exactRate = true, initialOffset = offset)

                                override fun rememberSonde(hz: Long) =
                                    SondeFrequency.remember(prefs, hz)

                                override fun select(
                                    protocol: String,
                                    enabled: Boolean,
                                    tuning: DecoderTuning?,
                                ) {
                                    RadioService.selection.setEnabled(protocol, enabled, tuning)
                                }

                                override fun pendingDecoder(
                                    protocol: String,
                                    tuning: DecoderTuning,
                                    reason: String,
                                ) =
                                    RadioService.selection.setEnabled(
                                        protocol,
                                        true,
                                        tuning,
                                        reason,
                                    )

                                override fun pcmStarted() =
                                    RadioService.selection.pcmSourceStarted()

                                override fun showSstv() = RadioService.decoders.showWindow()

                                override fun error(message: String) {
                                    rateAction = null
                                    decoderError = message
                                }
                            }
                        )
                    fun startDecoder(
                        protocol: String,
                        sondeHz: Long? = null,
                        enabled: Boolean = true,
                    ) = decoderActions.start(protocol, sondeHz, enabled, preferCurrentInput = true)
                    fun startAcars(planId: String) = decoderActions.startAcars(planId)
                    fun editChannel(c: Channel) {
                        cloningChannel = false
                        editingZones = catalog.zoneIds(c.id)
                        editingChannel = c
                    }
                    fun cloneChannel(c: Channel) {
                        editingZones = catalog.zoneIds(c.id)
                        editingChannel = c.cloneAsNew()
                        cloningChannel = true
                    }
                    fun newChannel() {
                        cloningChannel = false
                        runCatching {
                                val p = currentPreset()
                                editingZones =
                                    selectedZone?.takeIf { it != "favorites" }?.let { setOf(it) }
                                        ?: emptySet()
                                editingChannel =
                                    Channel(
                                        java.util.UUID.randomUUID().toString(),
                                        "New channel",
                                        p.radio.frequencyHz,
                                        p.receiver.mode,
                                        p.receiver.bandwidthHz,
                                        favorite = selectedZone == "favorites",
                                        zoom = p.zoom,
                                    )
                            }
                            .onFailure { catalogError = it.message }
                    }
                    fun recall(c: Channel, afterApplied: (() -> Unit)? = null) {
                        if (!radio.userCommands.allows()) return
                        RadioService.scanner.stop("Manual channel recall")
                        lifecycleScope.launch {
                            try {
                                RadioService.channelRecall.apply(
                                    this@MainActivity,
                                    prefs,
                                    c,
                                    object : ChannelRecallHost {
                                        override val busy
                                            get() = launchingDriver || fileBusy

                                        override val wavActive
                                            get() = RadioService.player.state.value.active

                                        override fun currentPreset() = readDecoderPreset()

                                        override fun beforeApply(
                                            channel: Channel,
                                            preset: StationPreset,
                                        ) {
                                            if (
                                                (preset.copy(id = "current", name = "Current") !=
                                                    currentPreset() ||
                                                    activeChannel != channel.id ||
                                                    RadioService.selection.active.value !=
                                                        channel.decoder)
                                            )
                                                rememberTuning()
                                            bandRestoreTarget = preset
                                        }

                                        override fun configure(settings: ReceiverSettings) =
                                            configureReceiver(settings)

                                        override suspend fun restore(
                                            current: RadioState,
                                            preset: StationPreset,
                                            decoder: String?,
                                        ) {
                                            frequency =
                                                "%.6f"
                                                    .format(
                                                        Locale.US,
                                                        preset.radio.frequencyHz / 1e6,
                                                    )
                                            if (!current.running || !current.rsp) {
                                                rate = preset.radio.sampleRate
                                                manual = preset.radio.gainIndex != null
                                                gain = (preset.radio.gainIndex ?: 0).toString()
                                            }
                                            prefs.edit {
                                                putString("frequency", frequency)
                                                putInt("rate", rate)
                                            }
                                            presetActions.restore(
                                                current,
                                                preset,
                                                "Recalling channel",
                                                restartCenter = channelRecallCenter(decoder, preset),
                                            )
                                        }

                                        override fun applied(
                                            channel: Channel,
                                            preset: StationPreset,
                                        ) {
                                            desiredFrequency = preset.radio.frequencyHz
                                            activeChannel = channel.id
                                            navigate("Radio")
                                        }
                                    },
                                    forReceiverStart = afterApplied != null,
                                )
                                afterApplied?.invoke()
                            } catch (e: kotlinx.coroutines.CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                catalogError = e.message ?: "Cannot recall channel"
                            }
                        }
                    }
                    fun launchManualReceiver(exactRate: Boolean = false) {
                        config()?.let {
                            launchDriver(
                                if (
                                    RadioService.selection.active.value == "ACARS" &&
                                        radio.acars.planId != "single"
                                )
                                    it.copy(frequencyHz = radio.acars.preset.value.centerHz)
                                else it,
                                exactRate = exactRate,
                            )
                        }
                    }
                    fun undoTuning() {
                        if (!radio.userCommands.allows()) return
                        tuningUndo.bind(undoContext())
                        val saved = tuningUndo.peek() ?: return
                        val current = radio.state.value
                        if (
                            launchingDriver ||
                                fileBusy ||
                                RadioService.player.state.value.active ||
                                bandRestoreTarget != null ||
                                (current.running &&
                                    desiredFrequency !=
                                        current.config.frequencyHz + current.channelOffsetHz)
                        )
                            return
                        if (!undoFitsSource(saved, current)) {
                            radio.message(
                                "Previous frequency is outside this source's captured span"
                            )
                            return
                        }
                        try {
                            val p =
                                current.receiverPreset(
                                    saved.preset,
                                    saved.decoder?.tuning?.centerHz
                                        ?: saved.preset.radio.frequencyHz,
                                    saved.decoder?.id,
                                    saved.decoder?.acarsPlanId,
                                )
                            saved.decoder?.acarsPlanId?.let(radio.acars::choosePreset)
                            if (!current.replay && !current.simulated && !current.rsp && currentSession != sessionAtBandEdit)
                                bandMemories.remember(tuningCheckpoint(), stepBand)
                            bandRestoreTarget = p
                            configureReceiver(p.receiver)
                            frequency = "%.6f".format(Locale.US, p.radio.frequencyHz / 1e6)
                            rate = p.radio.sampleRate
                            if (!state.running || state.sourceCapabilities?.gain is GainCapabilities.Indexed) {
                                manual = p.radio.gainIndex != null
                                gain = (p.radio.gainIndex ?: 14).toString()
                            }
                            autoLevel = saved.autoLevel
                            displayRange = saved.range
                            snapTaps = saved.snap
                            selectedZone = saved.zone
                            activeChannel = saved.channel
                            pendingView = null
                            val acarsCenter =
                                if (
                                    saved.decoder?.id == "ACARS" &&
                                        !current.replay &&
                                        !current.simulated
                                )
                                    saved.decoder.tuning?.centerHz
                                        ?: radio.acars.preset.value.centerHz
                                else null
                            presetActions.restore(
                                current,
                                p,
                                if (acarsCenter != null) "Undo ACARS preset" else "Undo tuning",
                                restartCenter = acarsCenter,
                            )
                            desiredFrequency = p.radio.frequencyHz
                            RadioService.selection.restoreSession(
                                saved.decoder,
                                if (current.running && current.rsp)
                                    current.decoderTuningAt(
                                        p.radio.frequencyHz,
                                        saved.decoder?.tuning?.centerHz ?: p.radio.frequencyHz,
                                        p.radio.sampleRate,
                                        p.receiver,
                                    )
                                else
                                    p.decoderTuning(
                                        if (
                                            current.running && (current.replay || current.simulated)
                                        )
                                            current.config.frequencyHz
                                        else saved.decoder?.tuning?.centerHz ?: p.radio.frequencyHz
                                    ),
                            )
                            tuningUndo.commit(saved)
                            navigate("Radio")
                        } catch (e: Exception) {
                            catalogError = e.message ?: "Cannot restore previous tuning"
                        }
                    }
                    val canUndo =
                        tuningUndo.available &&
                            !state.tuningLocked &&
                            !wav.active &&
                            !launchingDriver &&
                            !fileBusy &&
                            bandRestoreTarget == null &&
                            (!state.running ||
                                desiredFrequency ==
                                    state.config.frequencyHz + state.channelOffsetHz)
                    val zoneChannels = channelOrder.visible(catalog, selectedZone)
                    val zoneLabel =
                        when (selectedZone) {
                            null -> "All"
                            "favorites" -> "★ Favorites"
                            else -> catalog.zones.find { it.id == selectedZone }?.name ?: "All"
                        }
                    val listeningHz =
                        if (state.running) channelHz
                        else runCatching { parseRadioFrequency(frequency) }.getOrDefault(channelHz)
                    val tuned =
                        catalog.tunedChannel(activeChannel, listeningHz, state.receiver.mode)
                    val channelLabel =
                        radio.satelliteIdentity?.takeIf { state.running }
                            ?: tuned?.name
                            ?: if (
                                catalog.channels.count {
                                    it.freqHz == listeningHz && it.mode == state.receiver.mode
                                } > 1
                            )
                                "Multiple channels"
                            else "Unsaved frequency"
                    val channelControls: @Composable () -> Unit = {
                        RadioChannelControls(
                            catalog,
                            selectedZone,
                            zoneLabel,
                            channelLabel,
                            zoneChannels.isNotEmpty() &&
                                !wav.active &&
                                !launchingDriver &&
                                !fileBusy &&
                                (!state.running || (!state.replay && !state.simulated)),
                            onZone = { radio.userCommands.run { selectedZone = it } },
                            onStep = { delta ->
                                val current = zoneChannels.indexOfFirst { it.id == tuned?.id }
                                val next =
                                    if (current < 0) {
                                        if (delta > 0) 0 else zoneChannels.lastIndex
                                    } else Math.floorMod(current + delta, zoneChannels.size)
                                zoneChannels.getOrNull(next)?.let { recall(it) }
                            },
                            scanActive = scanSession.active,
                            onScan = { panel = FAVORITES_SCAN_PANEL },
                            hiddenSpectrumZones = spectrumZones.hidden,
                            onSpectrumZoneVisibility = spectrumZones::setVisible,
                        )
                    }
                    FavoriteScanViewSync { receipt ->
                        val p = receipt.preset
                        activeChannel = receipt.channel.id
                        desiredFrequency = p.radio.frequencyHz
                        frequency = "%.6f".format(Locale.US, p.radio.frequencyHz / 1e6)
                        bandRestoreTarget = null
                        pendingView = null
                        fine = false
                        zoom = p.zoom
                        floor = p.floor
                        smoothing = p.smoothing
                        stepHz = p.step
                    }
                    val acquisitionCaps = rememberReceiverCapabilities(state)
                    val acquisitionCenter =
                        if (state.running) state.config.frequencyHz
                        else resumePreset.radio.frequencyHz
                    val acquisitionRate = if (state.running) state.config.sampleRate else rate
                    val canSetRate =
                        decoderReconfigurationAllowed(state, launchingDriver, fileBusy) &&
                            !wav.active &&
                            (!state.running || (!state.replay && !state.simulated)) &&
                            !scanSession.active
                    fun selectAcquisitionRate(next: Int) {
                        rate = next
                        prefs.edit { putInt("rate", next) }
                        acquisitionCaps?.let { caps ->
                            ReceiverStartPreferences(getSharedPreferences("receiver-start", MODE_PRIVATE))
                                .remember(caps, RadioConfig(acquisitionCenter, next))
                        }
                    }
                    val acquisitionPicker: @Composable () -> Unit = {
                        SourceRateMenu(
                            acquisitionCaps,
                            acquisitionCenter,
                            acquisitionRate,
                            canSetRate,
                        ) { next ->
                            if (next != acquisitionRate && radio.userCommands.allows()) {
                                val config =
                                    state.config.copy(
                                        frequencyHz = acquisitionCenter,
                                        sampleRate = next,
                                    )
                                val mode = acquisitionCaps?.modeFor(config)
                                if (mode != null) {
                                    if (
                                        state.running &&
                                            kotlin.math.abs(state.channelOffsetHz.toLong()) +
                                                state.receiver.bandwidthHz / 2L >
                                                mode.usableBandwidthHz / 2L
                                    ) {
                                        radio.message(
                                            "Listening channel outside selected rate's usable span"
                                        )
                                    } else {
                                        rememberTuning()
                                        selectAcquisitionRate(next)
                                        if (state.running) {
                                            radio.stop("Changing selected IQ rate")
                                            launchDriver(
                                                config,
                                                exactRate = true,
                                                initialOffset = state.channelOffsetHz,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                    val recordingsContent: @Composable ColumnScope.() -> Unit = {
                        acquisitionPicker()
                        CaptureToolsContent(
                            state,
                            fileBusy,
                            iqCaptureSeconds,
                            { iqCaptureSeconds = it },
                        ) { action ->
                            when (action) {
                                CaptureAction.OpenSstv -> {
                                    startDecoder("SSTV")
                                    panel = null
                                }
                                CaptureAction.RecordWav -> {
                                    val hz = state.config.frequencyHz + state.channelOffsetHz
                                    val name =
                                        radio.satelliteIdentity
                                            ?: catalog.channels
                                                .filter {
                                                    it.freqHz == hz &&
                                                        it.mode == state.receiver.mode
                                                }
                                                .singleOrNull()
                                                ?.name
                                                .orEmpty()
                                    radio.startAudioRecording(audioDirectory, name)
                                }
                                CaptureAction.FinishWav -> {
                                    radio.finishAudioRecording()
                                }
                                CaptureAction.CaptureSigMf -> {
                                    lifecycleScope.launch {
                                        fileBusy = true
                                        try {
                                            val current = radio.state.value
                                            val listeningHz =
                                                current.config.frequencyHz + current.channelOffsetHz
                                            val name =
                                                radio.satelliteIdentity
                                                    ?: catalog
                                                        .tunedChannel(
                                                            activeChannel,
                                                            listeningHz,
                                                            current.receiver.mode,
                                                        )
                                                        ?.name
                                                        .orEmpty()
                                            val file =
                                                withContext(Dispatchers.IO) {
                                                    check(
                                                        iqDirectory.isDirectory ||
                                                            iqDirectory.mkdirs()
                                                    ) {
                                                        "Cannot create IQ storage"
                                                    }
                                                    File(
                                                        iqDirectory,
                                                        LibraryFiles.iqName(
                                                            listeningHz,
                                                            current.receiver.mode,
                                                            current.simulated,
                                                            name,
                                                            sigMf = true,
                                                        ),
                                                    )
                                                }
                                            radio.captureSigMf(file, iqCaptureSeconds)
                                        } catch (e: Exception) {
                                            audioActionStatus = "Cannot record SigMF: ${e.message}"
                                        } finally {
                                            fileBusy = false
                                        }
                                    }
                                }
                                CaptureAction.ImportWav -> {
                                    importAudio.launch(arrayOf("*/*"))
                                }
                                CaptureAction.ImportIq -> {
                                    openIq.launch(arrayOf("*/*"))
                                }
                            }
                        }
                    }
                    if (destination == "Radio") {
                        ReceiverScreen(
                            state,
                            source,
                            if (state.running) channelHz
                            else
                                runCatching { parseRadioFrequency(frequency) }
                                    .getOrDefault(channelHz),
                            launchingDriver,
                            fileBusy,
                            viewport,
                            levels,
                            smoothing,
                            radio.waterfall,
                            currentBand = stepBand,
                            fine = fine,
                            onFineChange = {
                                if (radio.userCommands.allows()) {
                                    fine = it
                                    prefs.edit { putBoolean("fineDrag", it) }
                                }
                            },
                            onLockChange = radio::lockTuning,
                            onGestureStart = { tuningGestures.begin() },
                            onGraphAction = { action, hz ->
                                when (action) {
                                    "Copy frequency" ->
                                        getSystemService(
                                                android.content.ClipboardManager::class.java
                                            )
                                            .setPrimaryClip(
                                                android.content.ClipData.newPlainText(
                                                    "Frequency",
                                                    "%.6f MHz".format(Locale.US, hz / 1e6),
                                                )
                                            )
                                    "Save channel" ->
                                        if (catalog.ready && !wav.active) {
                                            newChannel()
                                        }
                                    "Tune and record" ->
                                        if (
                                            !state.tuningLocked &&
                                                state.running &&
                                                !state.audioRecording &&
                                                !state.capturing
                                        ) {
                                            val recordingSource = state.sourceId
                                            val recordingReceiver = state.receiver
                                            select(hz)
                                            lifecycleScope.launch {
                                                runCatching {
                                                        kotlinx.coroutines.withTimeout(5000) {
                                                            while (
                                                                radio.state.value.config
                                                                    .frequencyHz +
                                                                    radio.state.value
                                                                        .channelOffsetHz != hz
                                                            ) {
                                                                check(
                                                                    radio.state.value.running &&
                                                                        radio.state.value
                                                                            .sourceId ==
                                                                            recordingSource
                                                                ) {
                                                                    "Receiver stopped before recording"
                                                                }
                                                                kotlinx.coroutines.delay(20)
                                                            }
                                                        }
                                                        // Let the ordered retune marker and
                                                        // settling interval pass before recording.
                                                        kotlinx.coroutines.delay(600)
                                                        val ready = radio.state.value
                                                        check(
                                                            ready.running &&
                                                                ready.sourceId == recordingSource &&
                                                                !ready.tuningLocked &&
                                                                ready.receiver ==
                                                                    recordingReceiver &&
                                                                ready.config.frequencyHz +
                                                                    ready.channelOffsetHz == hz
                                                        ) {
                                                            "Receiver changed before recording"
                                                        }
                                                        radio.startAudioRecording(
                                                            audioDirectory,
                                                            "Radio",
                                                        )
                                                    }
                                                    .onFailure { catalogError = it.message }
                                            }
                                        }
                                }
                            },
                            onFrequency = {
                                entryKhz = false
                                frequencyEntry =
                                    if (state.running) "%.6f".format(Locale.US, channelHz / 1e6)
                                    else frequency
                                frequencyError = null
                            },
                            onStep = { delta ->
                                select(
                                    if (fine) desiredFrequency + delta
                                    else
                                        TuningGrid.stepped(
                                            desiredFrequency,
                                            if (delta > 0) 1 else -1,
                                            stepHz,
                                            state.receiver.mode,
                                            band = stepBand,
                                        )
                                )
                            },
                            onTransform = { factor, pan -> transform(factor, pan) },
                            onTune = { tune(it) },
                            onFlankTune = { offset, peak ->
                                tuningGestures.tuneFlankOffset(offset, peak)
                            },
                            onStart = {
                                radio.log("UI START USB pressed")
                                config()?.let { requested ->
                                    val channel =
                                        savedChannelForReceiverStart(
                                            catalog,
                                            activeChannel,
                                            requested.frequencyHz,
                                            radio.state.value.receiver.mode,
                                            RadioService.selection.active.value,
                                        )
                                    if (channel != null)
                                        recall(channel) {
                                            launchManualReceiver(channel.sampleRate != null)
                                        }
                                    else launchManualReceiver()
                                }
                            },
                            onStop = {
                                pending = null
                                launchingDriver = false
                                rspPreparation?.cancel()
                                BuiltInUsbPermission.cancel()
                                RadioService.stop()
                            },
                            onCancelStart = {
                                pending = null
                                launchingDriver = false
                                rspPreparation?.cancel()
                                BuiltInUsbPermission.cancel()
                                radio.message("Start cancelled; press Start USB to retry")
                            },
                            onRecord = {
                                navigate("Library")
                                panel = "Capture tools"
                            },
                            onUndo = { undoTuning() },
                            canUndo = canUndo,
                            onVolume = { radio.setVolume(it) },
                            onMute = { radio.setMuted(!state.muted) },
                            onPanel = {
                                if (it == "RDS") {
                                    startDecoder("RDS", enabled = !rds.enabled)
                                } else if (it == "SSTV") startDecoder("SSTV")
                                else if (it == "Saved") navigate("Channels")
                                else if (it == "Recordings") navigate("Library")
                                else if (it == FAVORITES_SCAN_PANEL) {
                                    selectedZone = "favorites"
                                    panel = it
                                } else panel = it
                            },
                            onMode = {
                                if (radio.userCommands.allows()) {
                                    configureReceiver(state.receiver.copy(mode = it))
                                    fine = false
                                    prefs.edit { putBoolean("fineDrag", false) }
                                    stepHz = StepDefaults.forReceiver(listeningHz, it)
                                }
                            },
                            stations = spectrumChannels,
                            onRecallStation = { id ->
                                spectrumChannels.firstOrNull { it.id == id }?.let { recall(it) }
                            },
                            step = stepHz,
                            onStepChange = { value ->
                                if (radio.userCommands.allows()) {
                                    stepHz = value
                                    tuned?.let { channel ->
                                        prefs.edit { putLong("channelStepV1:${channel.id}", value) }
                                    }
                                }
                            },
                            wav = wav,
                            onSaveChannel = { newChannel() },
                            canSave = catalog.ready && !wav.active,
                            onNavigate = { navigate(it) },
                            onDigit = { digitTune(it) },
                            onQuick = { quickRf = true },
                            gainLabel = gainLabel,
                            rds = rds,
                            activeDecoder = activeDecoder,
                            decoderStatus = decoderStatus,
                            onOpenDecoder = {
                                when (activeDecoder) {
                                    "ACARS" -> panel = "ACARS"
                                    "SSTV" -> RadioService.decoders.showWindow()
                                    "RDS" -> panel = "RDS details"
                                    else -> panel = activeDecoder
                                }
                            },
                            notificationBlocked = noticesBlocked,
                            onEnableNotifications = { enablePlaybackNotice() },
                            channelControls = channelControls,
                        )
                    } else
                        DestinationScreen(
                            destination,
                            state.running && state.samples > 0 && !state.simulated && !state.replay,
                            { navigate(it) },
                        ) {
                            when (destination) {
                                "Satellites" ->
                                    SatelliteWorkspace(acquisitionRate) {
                                        satellite,
                                        profile,
                                        decoder,
                                        observer,
                                        manualOffset,
                                        targetRate ->
                                        runCatching {
                                                val live = radio.state.value
                                                val changeRate =
                                                    live.running &&
                                                        live.config.sampleRate != targetRate
                                                val issue =
                                                    if (changeRate || !live.running)
                                                        satelliteStartIssue(
                                                            live,
                                                            wav.active,
                                                            profile,
                                                            decoder,
                                                        )
                                                    else
                                                        RadioService.satellites.tuneIssue(
                                                            profile,
                                                            decoder,
                                                        )
                                                issue?.let { error(it) }
                                                check(
                                                    !live.running || !live.replay && !live.simulated
                                                ) {
                                                    "Live receiver required"
                                                }
                                                satelliteRateIssue(
                                                        acquisitionCaps,
                                                        profile,
                                                        targetRate,
                                                        decoder,
                                                    )
                                                    ?.let { error(it) }
                                                check(
                                                    !launchingDriver && !fileBusy && !wav.active
                                                ) {
                                                    "Wait for current operation"
                                                }
                                                rememberTuning()
                                                activeChannel = null
                                                pendingView = null
                                                bandRestoreTarget = null
                                                if (live.running && !changeRate) {
                                                    RadioService.satellites.tune(
                                                        satellite,
                                                        profile,
                                                        decoder,
                                                        observer,
                                                        manualOffset,
                                                    )
                                                } else {
                                                    if (changeRate)
                                                        radio.stop("Changing satellite IQ rate")
                                                    rate = targetRate
                                                    configureReceiver(profile.receiver())
                                                    val target =
                                                        currentPreset()
                                                            .copy(
                                                                receiver = profile.receiver(),
                                                                radio =
                                                                    currentPreset()
                                                                        .radio
                                                                        .copy(
                                                                            frequencyHz =
                                                                                profile.downlinkHz,
                                                                            sampleRate = targetRate,
                                                                        ),
                                                            )
                                                    pendingView = target
                                                    bandRestoreTarget = target
                                                    launchDriver(
                                                        target.radio,
                                                        SatelliteReceiverStart(
                                                            satellite,
                                                            profile,
                                                            decoder,
                                                            observer,
                                                            manualOffset,
                                                            radio.channelCommandRevision.get(),
                                                            RadioService.satellites
                                                                .preparationRevision,
                                                        ),
                                                        exactRate = true,
                                                    )
                                                }
                                                frequency =
                                                    "%.6f"
                                                        .format(Locale.US, profile.downlinkHz / 1e6)
                                                desiredFrequency = profile.downlinkHz
                                            }
                                            .onFailure {
                                                radio.message(
                                                    it.message ?: "Satellite tuning unavailable"
                                                )
                                            }
                                    }
                                "Channels" ->
                                    ChannelsScreen(
                                        catalog,
                                        selectedZone,
                                        { radio.userCommands.run { selectedZone = it } },
                                        channelRepository,
                                        channelOrder,
                                        fullscreen,
                                        { recall(it) },
                                        { editChannel(it) },
                                        { cloneChannel(it) },
                                        { newChannel() },
                                        csv,
                                    )
                                "Library" ->
                                    LibraryScreen(
                                        library,
                                        catalog,
                                        state,
                                        wav,
                                        fileBusy || launchingDriver,
                                        fullscreen,
                                        audioActionStatus,
                                        onTools = { panel = "Capture tools" },
                                        onImportWav = { importAudio.launch(arrayOf("*/*")) },
                                        onImportIq = { openIq.launch(arrayOf("*/*")) },
                                        onPlay = { item, decoder, identifySignal ->
                                            if (fileBusy || launchingDriver) return@LibraryScreen
                                            lifecycleScope.launch {
                                                fileBusy = true
                                                try {
                                                    val file = library.playable(item.id)
                                                    if (item.kind == AssetKind.AUDIO)
                                                        RadioService.play(this@MainActivity, file, decoder)
                                                    else {
                                                        val source = withContext(Dispatchers.IO) { openRecordedIq(file) }
                                                        RadioService.replay(this@MainActivity, source, decoder, identifySignal)
                                                        navigate("Radio")
                                                    }
                                                    if (decoder != null && decoder != "SSTV") {
                                                        recordingPanel = true
                                                        panel = if (decoder == "RDS") "RDS details" else decoder
                                                    }
                                                    audioActionStatus = ""
                                                } catch (e: kotlinx.coroutines.CancellationException) {
                                                    throw e
                                                } catch (e: Exception) {
                                                    audioActionStatus = "Cannot play recording: ${e.message}"
                                                } finally {
                                                    fileBusy = false
                                                }
                                            }
                                        },
                                        onOpenWavSstv = {
                                            if (RadioService.player.state.value.active) startDecoder("SSTV")
                                        },
                                        onExport = { item ->
                                            exportRecordingId = item.id
                                            saveRecording.launch(
                                                RecordingTitles.exportName(
                                                    item.title,
                                                    File(item.path).extension,
                                                )
                                            )
                                        },
                                        onToggle = { RadioService.toggle(this@MainActivity) },
                                        onStop = { RadioService.stop("Stopped WAV playback") },
                                        onSeek = { RadioService.seek(this@MainActivity, it) },
                                        decoded = decoded,
                                        onExportImage = { item ->
                                            exportDecodedId = item.id
                                            saveDecoded.launch(File(item.path).name)
                                        },
                                    )
                                else -> Unit
                            }
                        }
                    LiveImageOverlayContent {
                        DecoderLiveImageOverlays(
                            RadioService.decoders,
                            decoded,
                            onEnabled = { startDecoder("SSTV", enabled = it) },
                            onLibrary = { navigate("Library") },
                            onSsdvEnabled = { startDecoder("BALLOON", enabled = it) },
                        )
                    }
                    editingChannel?.let { c ->
                        key(c.id) {
                            ChannelEditor(
                                c,
                                editingZones,
                                catalog,
                                fullscreen,
                                zoom,
                                onDismiss = { editingChannel = null },
                                isClone = cloningChannel,
                                onSave = { value, zones, newZones ->
                                    channelRepository.save(value, zones, newZones)
                                },
                            )
                        }
                    }
                    decoderError?.let { message ->
                        ReceiverPanel(
                            "Decoder settings",
                            fullscreen,
                            onDismiss = {
                                decoderError = null
                                rateAction = null
                            },
                        ) {
                            Text(message)
                            rateAction?.let { (rate, apply) ->
                                OutlinedButton(
                                    onClick = {
                                        decoderError = null
                                        rateAction = null
                                        apply()
                                    }
                                ) {
                                    Text("Switch to $rateActionLabel")
                                }
                            }
                        }
                    }
                    catalogError?.let { message ->
                        ReceiverPanel(
                            "Channel library",
                            fullscreen,
                            onDismiss = { catalogError = null },
                        ) {
                            Text(message)
                        }
                    }
                    if (frequencyEntry != null)
                        ReceiverPanel(
                            "Tune frequency",
                            fullscreen,
                            onDismiss = { frequencyEntry = null },
                        ) {
                            OutlinedTextField(
                                value = frequencyEntry ?: "",
                                onValueChange = {
                                    frequencyEntry = it
                                    frequencyError = null
                                },
                                label = {
                                    Text(if (entryKhz) "Frequency · kHz" else "Frequency · MHz")
                                },
                                isError = frequencyError != null,
                                singleLine = true,
                                keyboardOptions =
                                    KeyboardOptions(keyboardType = KeyboardType.Decimal),
                                modifier = Modifier.fillMaxWidth(),
                            )
                            Row {
                                listOf(false, true).forEach { khz ->
                                    TextButton(
                                        onClick = {
                                            if (entryKhz != khz) {
                                                frequencyEntry =
                                                    frequencyEntry?.toDoubleOrNull()?.let {
                                                        if (khz) (it * 1000).toString()
                                                        else (it / 1000).toString()
                                                    } ?: ""
                                                entryKhz = khz
                                            }
                                        }
                                    ) {
                                        Text(if (khz) "kHz" else "MHz")
                                    }
                                }
                            }
                            frequencyError?.let {
                                Text(it, color = MaterialTheme.colorScheme.error)
                            }
                            Text("Hardware retunes may briefly interrupt audio.", fontSize = 12.sp)
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(
                                    onClick = {
                                        try {
                                            val hz =
                                                parseRadioFrequency(
                                                    if (entryKhz)
                                                        ((frequencyEntry?.toDoubleOrNull()
                                                                ?: error("Invalid frequency")) /
                                                                1000)
                                                            .toString()
                                                    else frequencyEntry ?: ""
                                                )
                                            if (state.running) select(hz)
                                            else {
                                                if (hz != parseRadioFrequency(frequency))
                                                    rememberTuning()
                                                frequency = "%.6f".format(Locale.US, hz / 1e6)
                                                prefs.edit { putString("frequency", frequency) }
                                            }
                                            frequencyEntry = null
                                        } catch (e: Exception) {
                                            frequencyError = e.message ?: "Invalid frequency"
                                        }
                                    }
                                ) {
                                    Text("Tune", maxLines = 1)
                                }
                                TextButton(onClick = { frequencyEntry = null }) {
                                    Text("Cancel", maxLines = 1)
                                }
                            }
                        }
                    if (
                        panel == "APRS" ||
                            panel == "AIS" ||
                            panel == "ADSB" ||
                            panel == "RS41" ||
                            panel == "ISM"
                    )
                        PacketPanel(
                            radio.packets,
                            radio.ais,
                            radio.adsb,
                            radio.rs41,
                            radio.ism,
                            fullscreen,
                            initialProtocol = panel!!,
                            eligibleRates = { id ->
                                val caps = selectedReceiverCapabilities(this@MainActivity, state)
                                val current = currentPreset()
                                val target =
                                    if (id == "ADSB") 1_090_000_000L else current.radio.frequencyHz
                                val center = if (state.replay) state.config.frequencyHz else target
                                val signal = state.decoderTuningAt(target, center).signal()
                                caps?.let {
                                    DecoderEligibility.rates(id, it, signal)
                                        .joinToString { rate ->
                                            it.modeFor(RadioConfig(signal.center, rate))!!
                                                .rateLabel()
                                        }
                                        .ifEmpty { "No eligible rate at this center" }
                                } ?: "Connect a source to see eligible rates"
                            },
                            radioFrequencyHz = currentPreset().radio.frequencyHz,
                            onDismiss = ::closeDecoderPanel,
                            canTuneProfile =
                                !recordingPanel && !wav.active &&
                                    !state.tuningLocked &&
                                    !launchingDriver &&
                                    !fileBusy &&
                                    !state.audioRecording &&
                                    !state.audioFinalizing &&
                                    !state.capturing &&
                                    (!state.running || (!state.replay && !state.simulated)),
                            onEnabled = { id, value -> startDecoder(id, enabled = value) },
                            onTuneProfile = { protocol, sondeHz ->
                                decoderActions.start(protocol, sondeHz)
                            },
                        )
                    if (showWelcome || panel == "Quick help")
                        QuickHelpPanel(fullscreen) {
                            quickHelp.dismiss()
                            showWelcome = false
                            if (panel == "Quick help") panel = null
                        }
                    if (panel == "RDS details")
                        RdsWorkspace(fullscreen, onDismiss = ::closeDecoderPanel) {
                            startDecoder("RDS", enabled = it)
                        }
                    if (panel == "BALLOON")
                        BalloonWorkspace(
                            fullscreen,
                            state.config.frequencyHz + state.channelOffsetHz,
                            ::closeDecoderPanel,
                            { startDecoder("BALLOON", enabled = it) },
                        )
                    panel?.takeIf { it in digitalVoiceDecoders }?.let { voiceId ->
                        DigitalVoiceWorkspace(voiceId, fullscreen, ::closeDecoderPanel,
                            { startDecoder(voiceId, enabled = it) }, state)
                    }
                    if (panel == "ACARS")
                        AcarsPanel(
                            radio.acars,
                            fullscreen,
                            onDismiss = ::closeDecoderPanel,
                            onStart = { id -> startAcars(id) },
                            onStop = { startDecoder("ACARS", enabled = false) },
                        )
                    if (
                        panel != null &&
                            panel != "Quick help" &&
                            panel !in digitalVoiceDecoders &&
                            panel != "BALLOON" &&
                            panel != "RDS details" &&
                            panel != "ACARS" &&
                            panel != "APRS" &&
                            panel != "AIS" &&
                            panel != "ADSB" &&
                            panel != "RS41" &&
                            panel != "ISM"
                    )
                        ReceiverPanel(
                            if (panel == "Controls") "Settings" else panel!!,
                            fullscreen,
                            onDismiss = { panel = null },
                            scrollable = panel != "Bands",
                        ) {
                            when (panel) {
                                FAVORITES_SCAN_PANEL -> {
                                    acquisitionPicker()
                                    FavoriteScanControls(
                                        channelOrder.visible(catalog, "favorites"),
                                        launchingDriver || fileBusy || wav.active,
                                        preset = { currentPreset() },
                                        beforeStart = { rememberTuning() },
                                    )
                                }
                                "About" -> AboutContent(fullscreen)
                                "Controls" -> {
                                    ReceiverSettingsContent(
                                        state,
                                        ReceiverSettingsUi(
                                            wav.active,
                                            zoom,
                                            squelchDraft,
                                            fullscreen,
                                            autoLevel,
                                            gainLabel,
                                            smoothing,
                                            rate,
                                            !state.running && !launchingDriver && !fileBusy,
                                            canStart,
                                            frequencyHz = resumePreset.radio.frequencyHz,
                                        ),
                                        ReceiverSettingsActions(
                                            lockTuning = radio::lockTuning,
                                            zoom = { transform(it, 0f) },
                                            configureReceiver = { configureReceiver(it) },
                                            squelchDraft = { squelchDraft = it },
                                            fullscreen = {
                                                fullscreen = it
                                                prefs.edit { putBoolean("fullscreen", it) }
                                                applyFullscreen()
                                            },
                                            displayLevels = { panel = "Display levels" },
                                            displayColors = { panel = "Display colors" },
                                            quickRf = {
                                                panel = null
                                                quickRf = true
                                            },
                                            smoothing = {
                                                smoothing = it
                                                prefs.edit { putBoolean("spectrumSmoothing", it) }
                                            },
                                            rate = { next -> radio.userCommands.run { selectAcquisitionRate(next) } },
                                            startTest = {
                                                config()?.let {
                                                    startReceiver(
                                                        TestToneSource(
                                                            if (
                                                                state.receiver.mode == DemodMode.WFM
                                                            )
                                                                50000
                                                            else if (
                                                                state.receiver.nfmBandwidthHz ==
                                                                    12500
                                                            )
                                                                2000
                                                            else 4000,
                                                            state.receiver.mode == DemodMode.AM,
                                                            if (
                                                                state.receiver.mode == DemodMode.USB
                                                            )
                                                                1
                                                            else if (
                                                                state.receiver.mode == DemodMode.LSB
                                                            )
                                                                -1
                                                            else 0,
                                                        ),
                                                        it,
                                                        true,
                                                    )
                                                }
                                                panel = null
                                            },
                                        ),
                                    )
                                    BandRegionSettings(editableBands)
                                    OutlinedButton(
                                        enabled =
                                            !state.running &&
                                                !wav.active &&
                                                !state.audioFinalizing &&
                                                !launchingDriver &&
                                                !fileBusy,
                                        onClick = {
                                            sessionStore.flush()
                                            bandMemories.flush()
                                            backupSuspended = true
                                            backupTools.launch(
                                                Intent(
                                                    this@MainActivity,
                                                    BackupActivity::class.java,
                                                )
                                            )
                                        },
                                    ) {
                                        Text("Backup / restore")
                                    }
                                    if (state.running || wav.active)
                                        Text(
                                            "Stop reception and playback to back up or restore.",
                                            fontSize = 12.sp,
                                        )
                                }
                                "Display levels",
                                "Display colors" ->
                                    DisplayLevelsContent(
                                        autoLevel,
                                        levels.floorDb,
                                        levels.topDb,
                                        floor,
                                        displayRange,
                                        snapTaps,
                                        onAuto = {
                                            autoLevel = it
                                            prefs.edit { putBoolean("autoDisplayLevel", it) }
                                        },
                                        onFloor = { floor = it },
                                        onFloorFinished = {
                                            prefs.edit { putFloat("floor", floor) }
                                        },
                                        onRange = { displayRange = it },
                                        onRangeFinished = {
                                            prefs.edit { putFloat("displayRange", displayRange) }
                                        },
                                        onSnap = {
                                            snapTaps = it
                                            prefs.edit { putBoolean("snapGraphTaps", it) }
                                        },
                                        onFocusContextChange = { enabled ->
                                            if (!enabled && (state.replay || state.simulated))
                                                zoom = CenteredTuning.fitZoom(zoom, state.channelOffsetHz, state.config.sampleRate)
                                        },
                                        initialColors = panel == "Display colors",
                                    )
                                "Bands" -> {
                                    var bandError by remember { mutableStateOf<String?>(null) }
                                    bandError?.let {
                                        Text(it, color = MaterialTheme.colorScheme.error)
                                    }
                                    if (bandRestoreTarget != null)
                                        Text("Restoring band settings…", fontSize = 12.sp)
                                    if (state.tuningLocked)
                                        Text(
                                            "Unlock tuning to select a band.",
                                            color = MaterialTheme.colorScheme.primary,
                                        )
                                    if (wav.active)
                                        Text(
                                            "Stop WAV playback before changing bands.",
                                            fontSize = 12.sp,
                                        )
                                    if (state.running && (state.replay || state.simulated))
                                        Text("Stop test/replay before changing bands.")
                                    BandsList(
                                        editableBands,
                                        fullscreen,
                                        enabled =
                                            bandRestoreTarget == null &&
                                                !wav.active &&
                                                !state.tuningLocked &&
                                                !launchingDriver &&
                                                !fileBusy &&
                                                (!state.running ||
                                                    (!state.replay && !state.simulated)),
                                        onSelect = bandSelect@{ shortcut, useDefaults ->
                                                if (!radio.userCommands.allows()) return@bandSelect
                                                if (currentSession != sessionAtBandEdit)
                                                    bandMemories.remember(currentSession, stepBand)
                                                val saved =
                                                    try {
                                                        shortcut.tuningSession(
                                                            currentSession,
                                                            if (useDefaults) null
                                                            else bandMemories.read(shortcut),
                                                            if (state.running)
                                                                state.sourceCapabilities
                                                            else null,
                                                        )
                                                    } catch (e: IllegalArgumentException) {
                                                        val error =
                                                            "${shortcut.band.label}: ${e.message ?: "Cannot select this band"}"
                                                        bandError = error
                                                        radio.message(error)
                                                        return@bandSelect
                                                    }
                                                preferredBandId = shortcut.id
                                                rememberTuning()
                                                val p = saved.preset
                                                saved.decoder
                                                    ?.acarsPlanId
                                                    ?.let(radio.acars::choosePreset)
                                                bandRestoreTarget = p
                                                configureReceiver(p.receiver)
                                                frequency =
                                                    "%.6f"
                                                        .format(
                                                            Locale.US,
                                                            p.radio.frequencyHz / 1e6,
                                                        )
                                                rate = p.radio.sampleRate
                                                if (
                                                    !state.running ||
                                                        state.sourceCapabilities?.gain is
                                                            GainCapabilities.Indexed
                                                ) {
                                                    manual = p.radio.gainIndex != null
                                                    gain = (p.radio.gainIndex ?: 14).toString()
                                                }
                                                desiredFrequency = p.radio.frequencyHz
                                                autoLevel = saved.autoLevel
                                                displayRange = saved.range
                                                snapTaps = saved.snap
                                                selectedZone = saved.zone
                                                activeChannel = saved.channel
                                                pendingView = null
                                                presetActions.restore(state, p, "Restoring band")
                                                panel = null
                                            },
                                    )
                                }
                                "Capture tools",
                                "Recordings",
                                "IQ reference" -> {
                                    recordingsContent()
                                }
                                else -> {
                                    DiagnosticsContent(state, source, usbInventory.description) { action ->
                                        if (
                                            action in
                                                listOf(
                                                    DiagnosticAction.SwitchUsb,
                                                    DiagnosticAction.IdentifyRsp,
                                                ) && !radio.userCommands.allows()
                                        )
                                            return@DiagnosticsContent
                                        when (action) {
                                            DiagnosticAction.DecoderPerformance -> {
                                                val owner = RadioService.selection
                                                if (owner.performanceDecoders.value.isEmpty()) {
                                                    val ids =
                                                        owner.beginPerformanceRun(
                                                            state.decoderTuning()
                                                        )
                                                    radio.log(
                                                        "Decoder performance started rate=${state.config.sampleRate} center=${state.config.frequencyHz} consumers=$ids"
                                                    )
                                                } else {
                                                    radio.log(radio.consumerPerformance())
                                                    owner.endPerformanceRun()
                                                    radio.log("Decoder performance ended")
                                                }
                                            }
                                            DiagnosticAction.IdentifyRsp -> {
                                                pending = null
                                                launchingDriver = false
                                                pendingView = null
                                                BuiltInUsbPermission.cancel()
                                                RadioService.selection.cancelPendingSource()
                                                RadioService.stop("USB identification")
                                                panel = null
                                                startActivity(
                                                    Intent()
                                                        .setClassName(
                                                            this@MainActivity,
                                                            "dev.carpathian.sdr.rsp.UsbIdentificationActivity",
                                                        )
                                                )
                                            }
                                            DiagnosticAction.RefreshUsb -> {
                                                usbInventory = usb.inventory()
                                            }
                                            DiagnosticAction.ExportLog -> {
                                                saveLog.launch(
                                                    "zare-${BuildConfig.VERSION_NAME}-${java.time.LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))}.txt"
                                                )
                                            }
                                            DiagnosticAction.SwitchUsb -> {
                                                val prefs =
                                                    getSharedPreferences("usbBackend", MODE_PRIVATE)
                                                val enabled = !prefs.getBoolean("builtIn", true)
                                                prefs.edit { putBoolean("builtIn", enabled) }
                                                radio.message(
                                                    if (enabled)
                                                        "Built-in USB selected for next Start"
                                                    else
                                                        "External SDR Driver selected for next Start"
                                                )
                                            }
                                            DiagnosticAction.GetDriver -> {
                                                startActivity(
                                                    Intent(
                                                        Intent.ACTION_VIEW,
                                                        "https://play.google.com/store/apps/details?id=marto.rtl_tcp_andro"
                                                            .toUri(),
                                                    )
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    startupError?.let { message ->
                        ReceiverPanel(
                            "Could not start receiver",
                            fullscreen,
                            onDismiss = { startupError = null },
                        ) {
                            Text(message)
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(onClick = { startupError = null }) {
                                    Text("OK", maxLines = 1)
                                }
                                startupRateAction?.let { (label, apply) ->
                                    TextButton(onClick = { startupError = null; startupRateAction = null; apply() }) {
                                        Text("Switch to $label")
                                    }
                                }
                                if (message.contains("Driver"))
                                    TextButton(
                                        onClick = {
                                            startupError = null
                                            startActivity(
                                                Intent(
                                                    android.provider.Settings
                                                        .ACTION_APPLICATION_DETAILS_SETTINGS,
                                                    "package:marto.rtl_tcp_andro".toUri(),
                                                )
                                            )
                                        }
                                    ) {
                                        Text("Driver settings", maxLines = 1)
                                    }
                                TextButton(
                                    onClick = {
                                        startupError = null
                                        panel = "Diagnostics"
                                    }
                                ) {
                                    Text("Diagnostics", maxLines = 1)
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private fun showStartError(message: String, failure: Exception? = null) {
        val issue = failure as? UnavailableSourceRate
        val activation = RadioService.selection.snapshot()
        val offset = startupOffset
        val satellite = satelliteStartup
        startupRateAction = null
        launchingDriver = false
        pending = null
        externalDriverRequest = null
        satelliteStartup = null
        startupOffset = null
        if (!radio.state.value.running && !RadioService.player.state.value.active) {
            if (issue != null && activation != null) {
                RadioService.selection.setEnabled(activation.id, true, activation.tuning, message)
                issue.nearestFor(activation)?.let { next ->
                    val target = issue.request.copy(sampleRate = next)
                    val label = issue.caps.modeFor(target)?.rateLabel() ?: formatIqRate(next)
                    startupRateAction = label to {
                        if (RadioService.selection.active.value == activation.id && !radio.state.value.running)
                            launchDriver(target, satellite, exactRate = true, initialOffset = offset)
                    }
                }
            } else RadioService.selection.sourceStopped()
        }
        startupError = message
        radio.message("Start failed: $message")
    }

    private fun startReceiver(source: SdrSource, config: RadioConfig, simulated: Boolean) {
        if (!radio.userCommands.allows()) {
            source.close()
            showStartError("Radio locked")
            return
        }
        try {
            val rates =
                ReceiverStartPreferences(getSharedPreferences("receiver-start", MODE_PRIVATE))
            val actual = rates.resolve(source.capabilities, config, exactStartupRate && !simulated)
            AcquisitionSession.validateReceiver(
                source,
                actual,
                dev.carpathian.sdr.core.ReceiverInput.from(source),
            )
            radio.message("Starting receiver service…")
            val satellite = satelliteStartup
            satelliteStartup = null
            val permitted = {
                satellite == null ||
                    satellite.permitted(
                        radio.state.value,
                        radio.channelCommandRevision.get(),
                        RadioService.player.state.value.active,
                        RadioService.satellites.preparationRevision,
                    )
            }
            check(permitted()) { "Satellite start was cancelled by a newer command" }
            RadioService.start(
                this,
                source,
                actual,
                simulated,
                ready = satellite?.let { { it.complete(RadioService.satellites) } },
                permitted = permitted,
                initialOffset = startupOffset.takeUnless { simulated },
            )
            startupOffset = null
            rates.remember(source.capabilities, actual)
        } catch (e: Exception) {
            source.close()
            showStartError("Receiver start failed: ${e.message}", e)
        }
    }

    private fun prepareRspStart(source: RspSource, config: RadioConfig) {
        try {
            AcquisitionSession.validateReceiver(
                source,
                config,
                dev.carpathian.sdr.core.ReceiverInput.from(source),
            )
        } catch (e: Exception) {
            source.close()
            showStartError(e.message ?: "Cannot prepare RSP")
            return
        }
        pending = config
        launchingDriver = true
        radio.message("Preparing RSP USB…")
        rspPreparation =
            lifecycleScope.launch {
                var replacement: android.hardware.usb.UsbDevice? = null
                try {
                    check(UsbIdentificationAccess.beginPreparation()) {
                        "Wait for the previous USB operation to finish"
                    }
                    try {
                        val idle =
                            kotlinx.coroutines.withTimeoutOrNull(4_000) {
                                while (!radio.acquisitionIdle) delay(25)
                                true
                            } ?: false
                        check(
                            idle &&
                                !radio.state.value.running &&
                                !RadioService.player.state.value.active
                        ) {
                            "Wait for the previous USB session to close"
                        }
                        if (withContext(Dispatchers.IO) { source.loadFirmwareIfNeeded() }) {
                            radio.message("RSP RAM firmware sent; waiting for USB reconnect…")
                            replacement = source.awaitFirmwareDevice()
                        }
                    } finally {
                        UsbIdentificationAccess.end()
                    }
                    lifecycle.withResumed {
                        if (pending !== config || !launchingDriver) {
                            source.close()
                        } else if (replacement == null) {
                            pending = null
                            launchingDriver = false
                            startReceiver(source, config, false)
                        } else {
                            source.close()
                            BuiltInUsbPermission.request(
                                this@MainActivity,
                                radio::log,
                                replacement,
                            ) { fresh, error ->
                                if (
                                    pending !== config ||
                                        !launchingDriver ||
                                        isDestroyed ||
                                        isFinishing
                                ) {
                                    fresh?.close()
                                    return@request
                                }
                                if (fresh !is RspSource) {
                                    fresh?.close()
                                    showStartError(error ?: "RSP USB permission failed")
                                    return@request
                                }
                                lifecycleScope.launch {
                                    lifecycle.withResumed {
                                        if (pending === config && launchingDriver) {
                                            pending = null
                                            launchingDriver = false
                                            startReceiver(fresh, config, false)
                                        } else fresh.close()
                                    }
                                }
                            }
                        }
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    source.close()
                    throw e
                } catch (e: Exception) {
                    source.close()
                    if (pending === config)
                        showStartError(e.message ?: "RSP USB preparation failed")
                } catch (e: LinkageError) {
                    source.close()
                    if (pending === config)
                        showStartError(e.message ?: "RSP native library unavailable")
                }
            }
    }

    private fun launchDriver(
        config: RadioConfig,
        satellite: SatelliteReceiverStart? = null,
        exactRate: Boolean = false,
        initialOffset: Int? = null,
    ) {
        if (!radio.userCommands.allows()) return
        satelliteStartup = satellite
        exactStartupRate = exactRate
        startupOffset = initialOffset
        val request = config.copy()
        pending = request
        launchingDriver = true
        launchAfterReceiverClose(
            lifecycleScope,
            current = { pending === request && launchingDriver && !isFinishing },
            closed = { radio.acquisitionIdle && radio.audioWorkers.get() == 0 },
            launch = { requestDriver(request) },
            timeout = { showStartError("Previous receiver is still closing") },
        )
    }

    private fun requestDriver(requested: RadioConfig) {
        val builtIn = getSharedPreferences("usbBackend", MODE_PRIVATE).getBoolean("builtIn", true)
        val config =
            try {
                if (builtIn) requested
                else
                    ReceiverStartPreferences(getSharedPreferences("receiver-start", MODE_PRIVATE))
                        .resolve(RtlTcpSource.CAPABILITIES, requested, exactStartupRate)
            } catch (e: Exception) {
                showStartError(e.message ?: "Receiver settings unavailable", e)
                return
            }
        if (UsbIdentificationAccess.active()) {
            showStartError("Close USB identification before starting reception")
            return
        }
        if (getSharedPreferences("usbBackend", MODE_PRIVATE).getBoolean("builtIn", true)) {
            pending = config
            launchingDriver = true
            BuiltInUsbPermission.request(this, radio::log) { source, error ->
                if (pending !== config || !launchingDriver || isDestroyed || isFinishing) {
                    source?.close()
                    return@request
                }
                launchingDriver = false
                pending = null
                if (source == null) showStartError(error ?: "USB permission failed")
                else
                    try {
                        val actual =
                            ReceiverStartPreferences(
                                    getSharedPreferences("receiver-start", MODE_PRIVATE)
                                )
                                .resolve(source.capabilities, config, exactStartupRate)
                        if (source is RspSource) prepareRspStart(source, actual)
                        else startReceiver(source, actual, false)
                    } catch (e: Exception) {
                        source.close()
                        showStartError(e.message ?: "Receiver settings unavailable", e)
                    }
            }
            return
        }

        startupError = null
        usbInventory = usb.inventory()
        if (usb.candidates().size != 1) {
            showStartError(
                "Connect exactly one Nooelec/RTL2832U receiver (0BDA:2832 or 2838). ${usbInventory.description}"
            )
            return
        }
        pending = config
        launchingDriver = true
        radio.message("Opening SDR Driver; approve USB access if asked…")
        lifecycleScope.launch {
            try {
                val selectedPort = withContext(Dispatchers.IO) { DriverLaunch.availablePort() }
                if (pending !== config || !launchingDriver) return@launch
                lifecycle.withResumed {
                    if (pending === config && launchingDriver) {
                        port = selectedPort
                        val intent =
                            Intent(Intent.ACTION_VIEW, DriverLaunch.uri(port, config).toUri())
                                .setPackage("marto.rtl_tcp_andro")
                        @Suppress("DEPRECATION")
                        val packageInfo = packageManager.getPackageInfo("marto.rtl_tcp_andro", 0)
                        radio.log("Driver installed version=${packageInfo.versionName}")
                        radio.log("Launching SDR Driver: port=$port $config")
                        externalDriverRequest = config
                        driver.launch(intent)
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                if (pending === config)
                    showStartError(
                        "Cannot launch SDR Driver. Install or enable marto.rtl_tcp_andro. ${e.message}"
                    )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        SpectrogramTextNotices.accept(radio.textMonitor, intent)
        SatelliteNavigation.accept(intent)
        requestedDestination = intent.getStringExtra(PlaybackNotice.DESTINATION)
        if (intent.getBooleanExtra("openRecordings", false)) openRecordingsRequested = true
    }

    override fun onSaveInstanceState(outState: Bundle) {
        externalDriverRequest
            ?.takeIf { it === pending }
            ?.takeUnless {
                getSharedPreferences("usbBackend", MODE_PRIVATE).getBoolean("builtIn", true)
            }
            ?.let {
                outState.putBoolean("driverPending", launchingDriver)
                outState.putLong("pendingFrequency", it.frequencyHz)
                outState.putInt("pendingRate", it.sampleRate)
                outState.putBoolean("exactStartupRate", exactStartupRate)
                startupOffset?.let { outState.putInt("startupOffset", it) }
                outState.putInt("pendingPort", port)
                outState.putInt("pendingGain", it.gainIndex ?: -1)
            }
        super.onSaveInstanceState(outState)
    }

    override fun onResume() {
        super.onResume()
        noticesBlocked = PlaybackNotice.blocked(this)
        RadioService.refreshNotice(this)
        if (::usb.isInitialized) usbInventory = usb.inventory()
        // A result should precede resume. Recover a restored/stale launch latch
        // only while our Activity is back in front, never during USB permission UI.
        val resumedRequest = externalDriverRequest
        if (
            launchingDriver &&
                resumedRequest != null &&
                pending === resumedRequest &&
                !getSharedPreferences("usbBackend", MODE_PRIVATE).getBoolean("builtIn", true)
        )
            lifecycleScope.launch {
                delay(1500)
                if (
                    lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED) &&
                        launchingDriver &&
                        pending === resumedRequest
                )
                    showStartError(
                        "SDR Driver returned without a result. Press Start USB to retry, then export the log if it repeats."
                    )
            }
    }

    override fun onDestroy() {
        if (
            pending != null &&
                getSharedPreferences("usbBackend", MODE_PRIVATE).getBoolean("builtIn", true)
        ) {
            pending = null
            rspPreparation?.cancel()
            BuiltInUsbPermission.cancel()
        }
        if (::usb.isInitialized) usb.unregister()
        super.onDestroy()
    }
}
