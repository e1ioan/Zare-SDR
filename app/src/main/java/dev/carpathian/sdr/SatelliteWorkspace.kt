package dev.carpathian.sdr

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.carpathian.sdr.core.*
import dev.carpathian.sdr.core.satellite.*
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.*

internal fun satelliteTime(t: Instant?) =
    t?.let {
        DateTimeFormatter.ofPattern("EEE d MMM HH:mm").withZone(ZoneId.systemDefault()).format(it)
    } ?: "Outside forecast window"

@Composable
internal fun SatelliteWorkspace(
    draftRate: Int,
    onTune: (SatelliteEntry, SatelliteProfile, Boolean, Observer?, Long, Int) -> Unit,
) {
    val context = LocalContext.current
    val repository = remember { SatelliteRepository.get(context) }
    val data by repository.state.collectAsStateWithLifecycle()
    val tracking by RadioService.satellites.state.collectAsStateWithLifecycle()
    val radio by RadioService.radio.state.collectAsStateWithLifecycle()
    val alertStatus by SatelliteReminders.status.collectAsStateWithLifecycle()
    val reminderFailure by SatelliteReminders.lastFailure.collectAsStateWithLifecycle()
    val opening by SatelliteNavigation.request.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var tabHistory by rememberSaveable { mutableStateOf(SatelliteTabHistory.initial) }
    var handledOpening by rememberSaveable { mutableStateOf<Long?>(null) }
    var splitLayout by remember { mutableStateOf(false) }
    val page = SatellitePage.valueOf(tabHistory.last())
    val tab = page.tab
    val detail = page == SatellitePage.DETAIL
    fun visit(tab: Int, detail: Boolean = false) {
        tabHistory =
            SatelliteTabHistory.open(tabHistory, SatellitePage.at(tab, detail && !splitLayout))
    }
    BackHandler(enabled = tabHistory.size > 1) {
        tabHistory = SatelliteTabHistory.back(tabHistory, splitLayout)
    }
    var catalog by rememberSaveable { mutableIntStateOf(-1) }
    var profileId by rememberSaveable { mutableStateOf("") }
    var passAos by rememberSaveable { mutableStateOf("") }
    var choicesLoaded by remember { mutableStateOf(false) }
    var removeEntry by remember { mutableStateOf<SatelliteEntry?>(null) }
    val snackbar = remember { SnackbarHostState() }
    var add by remember { mutableStateOf(false) }
    var paste by remember { mutableStateOf(false) }
    var observer by remember { mutableStateOf(false) }
    var custom by remember { mutableStateOf(false) }
    var editProfile by remember { mutableStateOf<SatelliteProfile?>(null) }
    var newProfile by remember { mutableStateOf(false) }
    var reminder by remember { mutableStateOf<Pair<SatelliteEntry, SatellitePass?>?>(null) }
    var overrideMinimum by remember { mutableStateOf<SatelliteEntry?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var menu by remember { mutableStateOf(false) }
    var offset by rememberSaveable { mutableStateOf("0") }
    var pointing by rememberSaveable { mutableStateOf(false) }
    var iqSeconds by rememberSaveable { mutableIntStateOf(60) }
    var now by remember { mutableStateOf(Instant.now()) }
    var permissionRevision by remember { mutableIntStateOf(0) }
    val exactAllowed = remember(permissionRevision) { SatelliteReminders.exact(context) }
    val noticeAllowed = remember(permissionRevision) { SatelliteReminders.allowed(context) }
    fun work(block: suspend () -> Unit) {
        scope.launch {
            busy = true
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = e.message ?: "Action unavailable"
            } finally {
                busy = false
            }
        }
    }
    val permission =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
            permissionRevision++
            SatelliteReminders.request(context)
        }
    fun askNotifications() {
        if (Build.VERSION.SDK_INT >= 33 && !SatelliteReminders.allowed(context))
            permission.launch(Manifest.permission.POST_NOTIFICATIONS)
    }
    LaunchedEffect(Unit) {
        repository.load()
        SatelliteUpdateJob.schedule(context, repository.state.value.autoUpdate)
        SatelliteReminders.request(context)
    }
    LaunchedEffect(
        data.entries,
        data.observer,
        data.minimumElevation,
        data.passReminders,
        permissionRevision,
    ) {
        SatelliteReminders.reschedule(context)
    }
    val owner = LocalLifecycleOwner.current
    DisposableEffect(owner) {
        val listener = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                permissionRevision++
                SatelliteReminders.request(context)
            }
        }
        owner.lifecycle.addObserver(listener)
        onDispose { owner.lifecycle.removeObserver(listener) }
    }
    LaunchedEffect(data.entries.isEmpty()) {
        if (!choicesLoaded && data.entries.isNotEmpty()) {
            if (opening == null) {
                catalog = data.selectedCatalogNumber ?: data.entries.first().catalogNumber
                profileId = data.selectedProfileId.orEmpty()
            }
            choicesLoaded = true
        }
    }
    LaunchedEffect(opening?.serial) {
        opening
            ?.takeIf { it.serial != handledOpening }
            ?.let {
                handledOpening = it.serial
                catalog = it.catalog
                profileId = it.profile.orEmpty()
                passAos = it.aos
                visit(1)
            }
    }
    LaunchedEffect(catalog, profileId, choicesLoaded) {
        if (choicesLoaded && catalog > 0)
            repository.select(catalog, profileId.takeIf { it.isNotBlank() })
    }
    LaunchedEffect(Unit) {
        while (isActive) {
            now = Instant.now()
            delay(1000)
        }
    }
    LaunchedEffect(data.autoUpdate, data.entries.map { it.catalogNumber }) {
        if (data.autoUpdate)
            withContext(Dispatchers.IO) {
                for (e in data.entries.filter { it.favorite }) {
                    ensureActive()
                    if (repository.blocked() != null) break
                    if (System.currentTimeMillis() >= repository.nextUpdate(e.catalogNumber))
                        if (runCatching { repository.refresh(e.catalogNumber) }.isFailure) break
                }
            }
    }
    var forecastError by remember { mutableStateOf("") }
    val passes by
        produceState<List<SatellitePass>?>(
            null,
            data.entries,
            data.observer,
            data.minimumElevation,
            data.predictionHours,
        ) {
            value = null
            val site = data.observer ?: return@produceState
            while (isActive) {
                val result =
                    withContext(Dispatchers.Default) {
                        val ctx = currentCoroutineContext()
                        val problems = mutableListOf<String>()
                        val all =
                            data.entries
                                .filter { it.orbit != null }
                                .flatMap { e ->
                                    runCatching {
                                            PassPrediction.predict(
                                                SatelliteOrbit(e.orbit!!),
                                                site,
                                                Instant.now(),
                                                data.predictionHours,
                                                e.effectiveElevation(data.minimumElevation),
                                            ) {
                                                !ctx.isActive
                                            }
                                        }
                                        .getOrElse {
                                            if (it is CancellationException) throw it
                                            problems += "${e.name}: ${it.message}"
                                            emptyList()
                                        }
                                }
                                .sortedBy { it.horizonRise ?: Instant.MIN }
                        all to problems.joinToString("\n")
                    }
                value = result.first
                forecastError = result.second
                delay(60000)
            }
        }
    val entry =
        data.entries.firstOrNull { it.catalogNumber == catalog } ?: data.entries.firstOrNull()
    val profile =
        entry?.profiles?.firstOrNull { it.id == profileId } ?: entry?.profiles?.firstOrNull()
    val requestedHistorical by
        produceState<SatellitePass?>(null, entry?.orbit, data.observer, passAos) {
            val t = runCatching { Instant.parse(passAos) }.getOrNull() ?: return@produceState
            val site = data.observer ?: return@produceState
            val orbit = entry?.orbit?.let(::SatelliteOrbit) ?: return@produceState
            value =
                withContext(Dispatchers.Default) {
                    runCatching {
                            PassPrediction.predict(orbit, site, t.minusSeconds(30), 2, 0.0)
                                .firstOrNull { p ->
                                    p.horizonRise?.let {
                                        kotlin.math.abs(
                                            java.time.Duration.between(t, it).seconds
                                        ) <= ReminderPolicy.MATCH_SECONDS
                                    } == true
                                }
                        }
                        .getOrNull()
                }
        }
    val selectedPass =
        passes
            ?.filter { it.catalogNumber == entry?.catalogNumber }
            ?.let { list ->
                val requested = runCatching { Instant.parse(passAos) }.getOrNull()
                if (requested == null) list.firstOrNull()
                else
                    list
                        .filter {
                            kotlin.math.abs(
                                java.time.Duration.between(requested, it.horizonRise ?: now).seconds
                            ) <= ReminderPolicy.MATCH_SECONDS
                        }
                        .minByOrNull {
                            kotlin.math.abs(
                                java.time.Duration.between(requested, it.horizonRise ?: now).seconds
                            )
                        }
            }
    val livePass =
        selectedPass
            ?: requestedHistorical?.takeIf {
                it.catalogNumber == entry?.catalogNumber && passAos.isNotEmpty()
            }
    val look by
        produceState<LookAngle?>(null, entry?.orbit, data.observer) {
            value = null
            val orbit = entry?.orbit?.let(::SatelliteOrbit) ?: return@produceState
            val site = data.observer ?: return@produceState
            while (isActive) {
                value =
                    withContext(Dispatchers.Default) {
                        runCatching { orbit.look(Instant.now(), site) }.getOrNull()
                    }
                delay(1000)
            }
        }
    val track by
        produceState<List<LookAngle>>(emptyList(), entry?.orbit, data.observer, livePass) {
            value = emptyList()
            val orbit = entry?.orbit?.let(::SatelliteOrbit) ?: return@produceState
            val site = data.observer ?: return@produceState
            while (isActive) {
                value =
                    withContext(Dispatchers.Default) {
                        val begin = livePass?.horizonRise ?: Instant.now()
                        val end = livePass?.horizonSet ?: begin.plusSeconds(5400)
                        val nanos = java.time.Duration.between(begin, end).toNanos()
                        runCatching {
                                (0..180).map { orbit.look(begin.plusNanos(nanos / 180 * it), site) }
                            }
                            .getOrDefault(emptyList())
                    }
                delay(60000)
            }
        }
    val importFile =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null)
                work {
                    val bytes =
                        withContext(Dispatchers.IO) {
                            context.contentResolver.openInputStream(uri)!!.use { input ->
                                val out = java.io.ByteArrayOutputStream()
                                val buf = ByteArray(8192)
                                while (true) {
                                    val n = input.read(buf)
                                    if (n < 0) break
                                    require(out.size() + n <= OrbitImport.MAX_BYTES) {
                                        "Import exceeds 1 MB"
                                    }
                                    out.write(buf, 0, n)
                                }
                                out.toByteArray()
                            }
                        }
                    repository.importText(bytes.toString(Charsets.UTF_8))
                }
        }
    fun selectPass(pass: SatellitePass) {
        catalog = pass.catalogNumber
        passAos = pass.horizonRise?.toString().orEmpty()
        visit(1)
    }
    fun leadMinutes(e: SatelliteEntry, p: SatellitePass): List<Int> =
        p.horizonRise?.let {
            ReminderPolicy.overrideFor(e.catalogNumber, it, data.passReminders.orEmpty())?.minutes
        } ?: e.notificationMinutes.orEmpty()
    val passList: @Composable () -> Unit = {
        SatellitePassList(
            data,
            passes,
            busy,
            forecastError,
            now,
            { value -> work { repository.minimum(value) } },
            { custom = true },
            { visit(3) },
            ::selectPass,
            ::leadMinutes,
            { e, pass -> reminder = e to pass },
            onPoint = { pass ->
                catalog = pass.catalogNumber
                passAos = pass.horizonRise?.toString().orEmpty()
                pointing = true
            },
        )
    }
    val live: @Composable () -> Unit = {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (entry == null) Text("Select a pass first")
            else {
                Text(entry.name, style = MaterialTheme.typography.titleLarge)
                if (livePass == null && passAos.isNotBlank())
                    Text(
                        "Requested AOS ${satelliteTime(runCatching{Instant.parse(passAos)}.getOrNull())}; this pass is unavailable with current orbital data"
                    )
                livePass?.let { p ->
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                if (p.continuouslyVisible) "Continuously visible"
                                else if (p.ongoing) "Ongoing · LOS ${satelliteTime(p.horizonSet)}"
                                else "AOS ${satelliteTime(p.horizonRise)}"
                            )
                            Text(
                                "Max %.0f°".format(p.maximum.elevationDeg),
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                        PassBell(leadMinutes(entry, p).size, p.horizonRise != null) {
                            reminder = entry to p
                        }
                    }
                    val start = p.horizonRise
                    val end = p.horizonSet
                    if (start != null && end != null && now >= start && now < end)
                        LinearProgressIndicator(
                            progress = {
                                (java.time.Duration.between(start, now).toMillis().toFloat() /
                                        java.time.Duration.between(start, end).toMillis())
                                    .coerceIn(0f, 1f)
                            },
                            modifier = Modifier.fillMaxWidth(),
                        )
                }
                look?.let { l ->
                    val future = livePass?.horizonRise?.let { it > now } == true
                    SatellitePlots(
                        if (future) livePass!!.maximum else l,
                        track,
                        if (future) "At peak" else "Now",
                        data.observer,
                        sensorVisible = !pointing,
                    )
                } ?: Text("Set observer and load orbit to see the sky track")
                PointAntennaAction { pointing = true }
                SatelliteFrequencyChooser(entry, profile) { p ->
                    RadioService.satellites.disarm("Profile selection changed")
                    profileId = p.id
                }
                profile?.let { p ->
                    val manualOffset = satelliteParseUnit(offset, 3)?.takeIf { it in -25000..25000 }
                    val caps = rememberReceiverCapabilities(radio)
                    var selectedRate by
                        rememberSaveable(entry.catalogNumber, p.id, draftRate, radio.sourceId) {
                            mutableIntStateOf(draftRate)
                        }
                    val liveOnly =
                        if (radio.running && (radio.replay || radio.simulated))
                            "Live receiver required"
                        else null
                    val generalIssue =
                        liveOnly
                            ?: satelliteStartIssue(
                                radio,
                                RadioService.player.state.value.active,
                                p,
                                false,
                            )
                    val issue = generalIssue ?: satelliteRateIssue(caps, p, selectedRate, false)
                    val decoderIssue =
                        generalIssue ?: satelliteRateIssue(caps, p, selectedRate, true)
                    SourceRateMenu(
                        caps,
                        p.downlinkHz,
                        selectedRate,
                        !busy && generalIssue == null,
                    ) {
                        selectedRate = it
                    }
                    val nearest =
                        if (decoderIssue != null && generalIssue == null && p.decoder != null)
                            caps
                                ?.sampleRatesAt(p.downlinkHz)
                                ?.filter { satelliteRateIssue(caps, p, it, true) == null }
                                ?.minByOrNull { kotlin.math.abs(it.toLong() - selectedRate) }
                        else null
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = {
                                onTune(
                                    entry,
                                    p,
                                    false,
                                    data.observer,
                                    manualOffset ?: 0,
                                    selectedRate,
                                )
                            },
                            enabled = !busy && issue == null && manualOffset != null,
                        ) {
                            Text("Tune")
                        }
                        if (p.decoder != null)
                            Button(
                                onClick = {
                                    onTune(
                                        entry,
                                        p,
                                        true,
                                        data.observer,
                                        manualOffset ?: 0,
                                        selectedRate,
                                    )
                                },
                                enabled = !busy && manualOffset != null && decoderIssue == null,
                            ) {
                                Text("Tune + ${p.decoder}")
                            }
                    }
                    (issue ?: decoderIssue.takeIf { p.decoder != null })?.let {
                        Text(it, style = MaterialTheme.typography.bodySmall)
                    }
                    if (nearest != null) {
                        TextButton(
                            enabled = !busy && manualOffset != null,
                            onClick = {
                                selectedRate = nearest
                                onTune(entry, p, true, data.observer, manualOffset ?: 0, nearest)
                            },
                        ) {
                            Text(
                                "Tune + ${p.decoder} at ${caps?.modeFor(RadioConfig(p.downlinkHz, nearest))?.rateLabel()}"
                            )
                        }
                    }
                    look?.let { l ->
                        Text(
                            "Az %.0f° · El %.0f° · %.0f km"
                                .format(l.azimuthDeg, l.elevationDeg, l.rangeKm),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        val delta = ReceiveDoppler.deltaHz(p.downlinkHz, l.rangeRateKmS)
                        val receive =
                            if (
                                tracking.armed &&
                                    tracking.catalogNumber == entry.catalogNumber &&
                                    tracking.profileId == p.id
                            )
                                tracking.appliedHz
                            else
                                manualOffset?.let {
                                    ReceiveDoppler.frequencyHz(p.downlinkHz, l.rangeRateKmS, it)
                                }
                        Text(
                            "Doppler ${satelliteOffset(delta)}${receive?.let { " · ${satelliteFrequency(it)}" }.orEmpty()}",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    OutlinedTextField(
                        offset,
                        {
                            if (tracking.armed)
                                RadioService.satellites.disarm("Offset changed; re-arm Doppler")
                            offset = it
                        },
                        label = { Text("Offset (kHz)") },
                        isError = manualOffset == null,
                        supportingText =
                            if (manualOffset == null) ({ Text("Enter −25 to +25 kHz") }) else null,
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row {
                        Switch(
                            tracking.armed &&
                                tracking.catalogNumber == entry.catalogNumber &&
                                tracking.profileId == p.id,
                            { enabled ->
                                if (!enabled) RadioService.satellites.disarm()
                                else
                                    runCatching {
                                            RadioService.satellites.arm(
                                                entry,
                                                p,
                                                checkNotNull(data.observer) {
                                                    "Set observer first"
                                                },
                                                checkNotNull(manualOffset) {
                                                    "Enter an offset within ±25 kHz"
                                                },
                                            )
                                        }
                                        .onFailure { error = it.message }
                            },
                            enabled = radio.running && !radio.tuningLocked,
                        )
                        Text("Doppler", Modifier.padding(start = 8.dp, top = 12.dp))
                    }
                    if (
                        tracking.catalogNumber == entry.catalogNumber &&
                            tracking.profileId == p.id &&
                            tracking.status.isNotBlank() &&
                            tracking.status !in setOf("Doppler off", "Doppler active")
                    )
                        Text(tracking.status, style = MaterialTheme.typography.bodySmall)
                    HorizontalDivider()
                    val thisProfileTuned =
                        RadioService.radio.satelliteIdentity == "${entry.name} · ${p.label}" &&
                            tracking.catalogNumber == entry.catalogNumber &&
                            tracking.profileId == p.id
                    Text("Record", style = MaterialTheme.typography.titleMedium)
                    if (!thisProfileTuned)
                        Text("Tune before recording", style = MaterialTheme.typography.bodySmall)
                    FlowRow {
                        ReferenceIq.CAPTURE_DURATIONS.forEach { seconds ->
                            FilterChip(
                                iqSeconds == seconds,
                                { iqSeconds = seconds },
                                label = { Text("${seconds}s IQ") },
                            )
                        }
                    }
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            enabled =
                                thisProfileTuned &&
                                    radio.running &&
                                    !radio.replay &&
                                    !radio.tuningLocked &&
                                    !radio.capturing &&
                                    !busy,
                            onClick = {
                                work {
                                    val directory = File(context.filesDir, "iq")
                                    withContext(Dispatchers.IO) {
                                        check(directory.isDirectory || directory.mkdirs())
                                    }
                                    val name =
                                        LibraryFiles.iqName(
                                            radio.config.frequencyHz + radio.channelOffsetHz,
                                            radio.receiver.mode,
                                            false,
                                            RadioService.radio.satelliteIdentity.orEmpty(),
                                            sigMf = true,
                                        )
                                    RadioService.radio.captureSigMf(
                                        File(directory, name),
                                        iqSeconds,
                                    )
                                }
                            },
                        ) {
                            Text("Record SigMF")
                        }
                        if (radio.audioRecording)
                            Button(onClick = { RadioService.radio.finishAudioRecording() }) {
                                Text("Stop WAV")
                            }
                        else
                            Button(
                                enabled =
                                    thisProfileTuned &&
                                        radio.running &&
                                        !radio.audioFinalizing &&
                                        !radio.tuningLocked,
                                onClick = {
                                    RadioService.radio.startAudioRecording(
                                        File(context.filesDir, "audio"),
                                        RadioService.radio.satelliteIdentity.orEmpty(),
                                    )
                                },
                            ) {
                                Text("Record WAV")
                            }
                    }
                    listOf(radio.captureStatus, radio.recordingStatus)
                        .filter {
                            it.isNotBlank() &&
                                it !in setOf("No capture yet", "No audio recording yet")
                        }
                        .forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
                }
                    ?: TextButton(onClick = { visit(2, true) }) {
                        Text("Add a receive profile in Satellites")
                    }
                look?.let { SatelliteTrackMap(track, data.observer, it) }
            }
        }
    }
    val catalogue: @Composable () -> Unit = {
        SatelliteCatalogue(data, now) { e ->
            catalog = e.catalogNumber
            profileId = ""
            visit(2, true)
        }
    }
    val satelliteDetail: @Composable () -> Unit = {
        SatelliteDetail(
            data,
            entry,
            now,
            busy,
            repository.blocked() != null,
            entry?.let { repository.nextUpdate(it.catalogNumber) } ?: 0L,
            { entry?.let { e -> work { repository.refresh(e.catalogNumber) } } },
            { overrideMinimum = it },
            { reminder = it to null },
            { editProfile = it },
            { newProfile = true },
            { visit(1) },
            { removeEntry = it },
        )
    }
    val settings: @Composable () -> Unit = {
        SatelliteSettings(
            data,
            repository.blocked(),
            alertStatus,
            reminderFailure,
            noticeAllowed,
            exactAllowed,
            { observer = true },
            { value -> work { repository.autoUpdate(value) } },
            { work { repository.resumeDownloads() } },
            ::askNotifications,
        )
    }
    Column(Modifier.fillMaxSize().padding(12.dp)) {
        Row {
            Text("Satellites", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
            SatelliteClock(now, livePass, entry?.name)
            if (tab == 2)
                Box {
                    TextButton(onClick = { menu = true }) { Text("+") }
                    DropdownMenu(menu, { menu = false }) {
                        DropdownMenuItem(
                            text = { Text("Add NORAD number") },
                            onClick = {
                                menu = false
                                add = true
                            },
                        )
                        DropdownMenuItem(
                            text = { Text("Import file") },
                            onClick = {
                                menu = false
                                importFile.launch(arrayOf("*/*"))
                            },
                        )
                        DropdownMenuItem(
                            text = { Text("Paste TLE / GP JSON") },
                            onClick = {
                                menu = false
                                paste = true
                            },
                        )
                    }
                }
        }
        FlowRow {
            listOf("Passes", "Live", "Satellites", "Settings").forEachIndexed { i, label ->
                FilterChip(tab == i, { visit(i) }, label = { Text(label) })
            }
        }
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
            SideEffect { splitLayout = maxWidth >= 700.dp }
            if (maxWidth >= 700.dp && tab != 3)
                Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    Box(Modifier.weight(1f).fillMaxHeight()) {
                        if (tab == 2) catalogue() else passList()
                    }
                    Box(Modifier.weight(1f).fillMaxHeight()) {
                        if (tab == 2) satelliteDetail() else live()
                    }
                }
            else
                when (tab) {
                    0 -> passList()
                    1 -> live()
                    2 ->
                        if (detail) {
                            Column {
                                TextButton(onClick = { visit(2) }) { Text("Back to catalogue") }
                                satelliteDetail()
                            }
                        } else catalogue()
                    else -> settings()
                }
        }
        SnackbarHost(snackbar)
    }
    removeEntry?.let { target ->
        AlertDialog(
            onDismissRequest = { removeEntry = null },
            title = { Text("Remove satellite?") },
            text = {
                Text(
                    "Remove ${target.name} (NORAD ${target.catalogNumber}), its receive profiles and its pass alerts?"
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        removeEntry = null
                        work {
                            val removed = repository.remove(target.catalogNumber) ?: return@work
                            val updated = repository.state.value
                            catalog =
                                updated.selectedCatalogNumber
                                    ?: updated.entries.firstOrNull()?.catalogNumber
                                    ?: -1
                            profileId = updated.selectedProfileId.orEmpty()
                            passAos = ""
                            choicesLoaded = updated.entries.isNotEmpty()
                            visit(2)
                            scope.launch {
                                snackbar.currentSnackbarData?.dismiss()
                                if (
                                    snackbar.showSnackbar(
                                        "Removed ${target.name}",
                                        "Undo",
                                        duration = SnackbarDuration.Long,
                                    ) == SnackbarResult.ActionPerformed
                                )
                                    work { repository.undoRemove(removed) }
                            }
                        }
                    }
                ) {
                    Text("Remove")
                }
            },
            dismissButton = { TextButton(onClick = { removeEntry = null }) { Text("Cancel") } },
        )
    }
    if (pointing) AntennaPointingScreen(entry, data, livePass, repository) { pointing = false }
    if (observer)
        ObserverEditor(data, { observer = false }) { o, min, h ->
            work { repository.observer(o, min, h) }
            observer = false
        }
    if (custom)
        SatelliteTextDialog(
            "Minimum elevation (0–89°)",
            data.minimumElevation.toString(),
            { custom = false },
        ) { text ->
            work { repository.minimum(text.toDouble()) }
            custom = false
        }
    overrideMinimum?.let { e ->
        SatelliteMinimumDialog(e, { overrideMinimum = null }) { value ->
            work {
                repository.satelliteOptions(e.catalogNumber, value, e.notificationMinutes.orEmpty())
            }
            overrideMinimum = null
        }
    }
    if (add)
        SatelliteTextDialog("NORAD catalogue number", "25544", { add = false }) { text ->
            work { repository.add(text.toInt()) }
            add = false
        }
    if (paste)
        SatelliteTextDialog("Paste TLE / GP JSON", "", { paste = false }, multiline = true) { text
            ->
            work { repository.importText(text) }
            paste = false
        }
    if (newProfile || editProfile != null)
        entry?.let { e ->
            ProfileEditor(
                editProfile,
                {
                    newProfile = false
                    editProfile = null
                },
            ) { p ->
                work {
                    repository.profile(e.catalogNumber, p)
                    profileId = p.id
                }
                newProfile = false
                editProfile = null
            }
        }
    reminder?.let { (e, p) ->
        val aos = p?.horizonRise
        val existing =
            aos?.let {
                ReminderPolicy.overrideFor(e.catalogNumber, it, data.passReminders.orEmpty())
            }
        ReminderEditor(
            e.name,
            existing?.minutes ?: e.notificationMinutes.orEmpty(),
            p != null,
            { reminder = null },
            inherit = {
                if (aos != null) work { repository.passReminder(e.catalogNumber, aos, null, null) }
                reminder = null
            },
        ) { minutes ->
            if (minutes.isNotEmpty()) askNotifications()
            work {
                if (aos != null)
                    repository.passReminder(
                        e.catalogNumber,
                        aos,
                        minutes,
                        if (entry?.catalogNumber == e.catalogNumber) profile?.id
                        else e.profiles.firstOrNull()?.id,
                    )
                else repository.satelliteOptions(e.catalogNumber, e.minimumElevation, minutes)
            }
            reminder = null
        }
    }
    error?.let { message ->
        AlertDialog(
            onDismissRequest = { error = null },
            title = { Text("Satellite action unavailable") },
            text = { Text(message) },
            confirmButton = {
                LiveImageLayerAnchor()
                TextButton(onClick = { error = null }) { Text("OK") }
            },
        )
    }
}
