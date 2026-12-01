package dev.carpathian.sdr

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.carpathian.sdr.core.decoders.*
import dev.carpathian.sdr.core.decoders.adsb.AdsbPacketReport
import dev.carpathian.sdr.core.decoders.aprs.*
import dev.carpathian.sdr.core.decoders.ism.IsmPacketReport
import dev.carpathian.sdr.core.decoders.ism.IsmSensorFilterMode
import dev.carpathian.sdr.core.decoders.ism.sensorKey
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal fun packetText(p: AprsEvent.Packet): String =
    when (val report = p.report) {
        is AprsReport.Position ->
            "%.5f, %.5f · %s".format(Locale.US, report.latitude, report.longitude, report.comment)
        is AprsReport.Status -> report.text
        is AprsReport.Message ->
            "${report.kind} → ${report.addressee}: ${report.text}" +
                (report.messageId?.let { " {$it}" } ?: "")
        else -> "Raw AX.25 · unsupported payload"
    }

@Composable
internal fun PacketPanel(
    coordinator: PacketCoordinator,
    aisCoordinator: IqPacketCoordinator,
    adsbCoordinator: IqPacketCoordinator,
    rs41Coordinator: IqPacketCoordinator,
    ismCoordinator: IqPacketCoordinator,
    fullscreen: Boolean,
    initialProtocol: String = "APRS",
    radioFrequencyHz: Long,
    eligibleRates: (String) -> String = { "" },
    onDismiss: () -> Unit,
    canTuneProfile: Boolean,
    onEnabled: (String, Boolean) -> Unit,
    onTuneProfile: (String, Long?) -> Unit,
) {
    val activeDecoder by RadioService.selection.active.collectAsStateWithLifecycle()
    val aprsState by coordinator.state.collectAsStateWithLifecycle()
    val aisState by aisCoordinator.state.collectAsStateWithLifecycle()
    val adsbState by adsbCoordinator.state.collectAsStateWithLifecycle()
    val rs41State by rs41Coordinator.state.collectAsStateWithLifecycle()
    val landscape =
        androidx.compose.ui.platform.LocalConfiguration.current.orientation ==
            android.content.res.Configuration.ORIENTATION_LANDSCAPE
    val ismState by ismCoordinator.state.collectAsStateWithLifecycle()
    val sensors by coordinator.targets.sensors.collectAsStateWithLifecycle()
    var selectedSensor by rememberSaveable { mutableStateOf<String?>(null) }
    var sensorFilterKey by rememberSaveable { mutableStateOf<String?>(null) }
    var sensorFilterLabel by rememberSaveable { mutableStateOf("") }
    var sensorFilterMode by rememberSaveable { mutableStateOf(IsmSensorFilterMode.ALL.name) }
    val filterMode = IsmSensorFilterMode.valueOf(sensorFilterMode)
    var sensorFilterMenu by remember { mutableStateOf(false) }
    fun setSensorFilter(key: String, label: String, mode: IsmSensorFilterMode) {
        sensorFilterKey = key
        sensorFilterLabel = label
        sensorFilterMode = mode.name
        if (mode == IsmSensorFilterMode.ONLY) selectedSensor = key
        if (mode == IsmSensorFilterMode.EXCLUDE && selectedSensor == key) selectedSensor = null
    }
    var historyOpen by remember { mutableStateOf(false) }
    val targets by coordinator.targets.state.collectAsStateWithLifecycle()
    var protocol by rememberSaveable { mutableStateOf(initialProtocol) }
    val state =
        when (protocol) {
            "AIS" -> aisState
            "ADSB" -> adsbState
            "ISM" -> ismState
            "RS41" -> rs41State
            else -> aprsState
        }
    val packets = state.reports.map { coordinator.targets.enriched(it) }
    val shownTargets = targets.filter { it.protocol.equals(protocol, true) }
    var tab by rememberSaveable(protocol) { mutableStateOf("Targets") }
    var query by rememberSaveable(protocol) { mutableStateOf("") }
    var search by rememberSaveable { mutableStateOf(false) }
    var settings by remember { mutableStateOf(false) }
    val filteredTargets =
        shownTargets.asReversed().filter {
            decoderMatches(query, it.name, reportTitle(it.lastReport), reportText(it.lastReport))
        }
    val filteredPackets =
        packets.asReversed().filter {
            (protocol != "ISM" ||
                (it as? IsmPacketReport)?.let { r ->
                    filterMode.matches(sensorFilterKey, r.event.sensorKey())
                } == true) && decoderMatches(query, reportTitle(it), reportText(it))
        }
    val filteredSensors =
        sensors.asReversed().filter {
            filterMode.matches(sensorFilterKey, it.key) &&
                decoderMatches(query, it.model, it.displayId, sensorText(it))
        }
    var selectedTarget by rememberSaveable(protocol) { mutableStateOf<String?>(null) }
    var mapFocus by
        rememberSaveable(protocol, stateSaver = DecoderFocusSaver) {
            mutableStateOf<ReceivedMapFocus?>(null)
        }
    var mapReportKey by rememberSaveable(protocol) { mutableStateOf<String?>(null) }
    var mapReport by
        remember(protocol) {
            mutableStateOf(packets.firstOrNull { decoderReportKey(it) == mapReportKey })
        }
    LaunchedEffect(mapReportKey, packets) {
        if (mapReport == null)
            mapReport = packets.firstOrNull { decoderReportKey(it) == mapReportKey }
    }
    var mapRequest by rememberSaveable(protocol) { mutableIntStateOf(0) }
    fun showOnMap(focus: ReceivedMapFocus?, report: PacketReport) {
        if (focus == null) return
        mapFocus = focus.copy(request = ++mapRequest)
        mapReport = report
        mapReportKey = decoderReportKey(report)
        selectedTarget = focus.id
        if (!landscape) tab = "Map"
    }
    var aprsEntry by rememberSaveable { mutableStateOf(false) }
    var sondeEntry by remember { mutableStateOf(false) }
    var sondeText by remember { mutableStateOf("") }
    var sondeError by remember { mutableStateOf<String?>(null) }
    var tools by remember { mutableStateOf(false) }
    var iqInfo by remember { mutableStateOf(false) }
    var info by remember { mutableStateOf(false) }
    var detail by remember { mutableStateOf<PacketReport?>(null) }
    var exportPackets by remember { mutableStateOf<List<PacketReport>>(emptyList()) }
    var feedback by remember { mutableStateOf<String?>(null) }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val export =
        rememberLauncherForActivityResult(
            ActivityResultContracts.CreateDocument("application/x-ndjson")
        ) { uri ->
            if (uri != null) {
                val copy = exportPackets
                scope.launch {
                    feedback =
                        runCatching {
                                withContext(Dispatchers.IO) {
                                    checkNotNull(context.contentResolver.openOutputStream(uri))
                                        .bufferedWriter()
                                        .use { writer ->
                                            copy.forEach {
                                                writer.appendLine(reportJson(it).toString())
                                            }
                                        }
                                }
                                "Exported ${copy.size} packets"
                            }
                            .getOrElse { "Export failed: ${it.message}" }
                }
            }
            exportPackets = emptyList()
        }
    val resultControls: @Composable () -> Unit = {
        val tabs =
            if (landscape || protocol == "ISM") listOf("Targets", "Packets")
            else listOf("Targets", "Packets", "Map")
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f)) {
                DecoderTabs(
                    tabs.map { if (it == "Targets") decoderEntityLabel(protocol) else it },
                    tabs.indexOf(tab).coerceAtLeast(0),
                ) {
                    tab = tabs[it]
                }
            }
            IconButton(
                onClick = {
                    search = !search
                    if (!search) query = ""
                },
                modifier = Modifier.semantics { contentDescription = "Search decoded results" },
            ) {
                Icon(painterResource(R.drawable.ic_decoder_search), contentDescription = null)
            }
        }
        if (protocol == "ISM") {
            Box(Modifier.fillMaxWidth()) {
                TextButton(onClick = { sensorFilterMenu = true }) {
                    Text(
                        when (filterMode) {
                            IsmSensorFilterMode.ALL -> "All sensors ▾"
                            IsmSensorFilterMode.ONLY -> "Only $sensorFilterLabel ▾"
                            IsmSensorFilterMode.EXCLUDE -> "Except $sensorFilterLabel ▾"
                        },
                        maxLines = 2,
                    )
                }
                DropdownMenu(sensorFilterMenu, onDismissRequest = { sensorFilterMenu = false }) {
                    DropdownMenuItem(
                        text = { Text("Show all sensors") },
                        onClick = {
                            sensorFilterMode = IsmSensorFilterMode.ALL.name
                            sensorFilterMenu = false
                        },
                    )
                    val key = sensorFilterKey
                    if (key != null) {
                        DropdownMenuItem(
                            text = { Text("Show only $sensorFilterLabel") },
                            onClick = {
                                setSensorFilter(key, sensorFilterLabel, IsmSensorFilterMode.ONLY)
                                sensorFilterMenu = false
                            },
                        )
                        DropdownMenuItem(
                            text = { Text("Hide $sensorFilterLabel") },
                            onClick = {
                                setSensorFilter(key, sensorFilterLabel, IsmSensorFilterMode.EXCLUDE)
                                sensorFilterMenu = false
                            },
                        )
                    } else {
                        DropdownMenuItem(
                            text = { Text("Choose a sensor from its row menu") },
                            enabled = false,
                            onClick = {},
                        )
                    }
                }
            }
        }
        if (search)
            OutlinedTextField(
                query,
                { query = it },
                Modifier.fillMaxWidth(),
                label = { Text("Search ${decoderEntityLabel(protocol).lowercase()} and packets") },
                singleLine = true,
                trailingIcon = {
                    TextButton(
                        onClick = {
                            query = ""
                            search = false
                        }
                    ) {
                        Text("Clear")
                    }
                },
            )
    }

    DecoderWorkspace(
        decoderLabel(protocol),
        fullscreen,
        onDismiss,
        status = {
            DecoderStatus(
                if (landscape)
                    "%.6f MHz · %s".format(Locale.US, radioFrequencyHz / 1e6, state.status)
                else state.status + (state.source?.let { " · $it" } ?: ""),
                state.enabled,
            ) { value ->
                if (value && protocol == "RS41" && canTuneProfile) {
                    sondeText =
                        "%.6f"
                            .format(
                                Locale.US,
                                SondeFrequency.initial(
                                    context.getSharedPreferences("radio", Context.MODE_PRIVATE),
                                    radioFrequencyHz,
                                ) / 1e6,
                            )
                    sondeError = null
                    sondeEntry = true
                } else onEnabled(protocol, value)
            }
        },
        actions = {
            Box {
                IconButton(
                    onClick = { settings = true },
                    modifier = Modifier.semantics { contentDescription = "Decoder settings" },
                ) {
                    Icon(painterResource(R.drawable.ic_decoder_settings), contentDescription = null)
                }
                DropdownMenu(settings, onDismissRequest = { settings = false }) {
                    DecoderMenuItems(
                        available =
                            decoderOrder.filter {
                                it in listOf("APRS", "AIS", "ADSB", "RS41", "ISM")
                            },
                        active = activeDecoder,
                        onOff = {
                            RadioService.selection.active.value?.let {
                                RadioService.selection.setEnabled(it, false)
                            }
                            settings = false
                        },
                        onSelect = {
                            protocol = it
                            settings = false
                            mapFocus = null
                            mapReport = null
                            mapReportKey = null
                            selectedTarget = null
                        },
                    )
                    DropdownMenuItem(
                        text = {
                            Text(
                                when (protocol) {
                                    "AIS" -> "Receive AIS A+B · 162.000 MHz"
                                    "ADSB" -> "Receive ADS-B · 1090 MHz"
                                    "ISM" -> "Receive ISM sensors · 433.920 MHz"
                                    "RS41" -> "Tune RS41 frequency…"
                                    else -> "Tune APRS frequency…"
                                }
                            )
                        },
                        enabled = canTuneProfile,
                        onClick = {
                            settings = false
                            if (protocol == "RS41") {
                                sondeText =
                                    "%.6f"
                                        .format(
                                            Locale.US,
                                            SondeFrequency.initial(
                                                context.getSharedPreferences(
                                                    "radio",
                                                    Context.MODE_PRIVATE,
                                                ),
                                                radioFrequencyHz,
                                            ) / 1e6,
                                        )
                                sondeError = null
                                sondeEntry = true
                            } else if (protocol == "APRS") aprsEntry = true
                            else
                                onTuneProfile(protocol, if (protocol == "ISM") 433920000L else null)
                        },
                    )
                    if (protocol == "ISM") {
                        DropdownMenuItem(
                            text = { Text("Receive ISM sensors · 868.300 MHz") },
                            enabled = canTuneProfile,
                            onClick = {
                                settings = false
                                onTuneProfile("ISM", 868300000L)
                            },
                        )
                    }
                    if (protocol == "ADSB") AircraftOnlineMenuItem { settings = false }
                    if (protocol == "RS41") {
                        val last =
                            SondeFrequency.last(
                                context.getSharedPreferences("radio", Context.MODE_PRIVATE)
                            )
                        DropdownMenuItem(
                            text = {
                                Text(
                                    if (last != null)
                                        "Tune last sonde · %.6f MHz".format(Locale.US, last / 1e6)
                                    else "Tune 403.000 MHz · band starting point"
                                )
                            },
                            enabled = canTuneProfile,
                            onClick = {
                                settings = false
                                onTuneProfile("RS41", last ?: 403000000L)
                            },
                        )
                    }
                }
            }
            Box {
                IconButton(
                    onClick = { tools = true },
                    modifier = Modifier.semantics { contentDescription = "Decoder actions" },
                ) {
                    Icon(painterResource(R.drawable.ic_decoder_more), contentDescription = null)
                }
                DropdownMenu(tools, onDismissRequest = { tools = false }) {
                    DropdownMenuItem(
                        text = { Text("Export all retained $protocol packets") },
                        enabled = packets.isNotEmpty(),
                        onClick = {
                            tools = false
                            exportPackets = packets
                            export.launch("Zare-$protocol.ndjson")
                        },
                    )
                    DropdownMenuItem(
                        text = { Text("Clear $protocol history") },
                        onClick = {
                            tools = false
                            when (protocol) {
                                "AIS" -> aisCoordinator.clear()
                                "ADSB" -> adsbCoordinator.clear()
                                "ISM" -> {
                                    ismCoordinator.clear()
                                    sensorFilterKey = null
                                    sensorFilterLabel = ""
                                    sensorFilterMode = IsmSensorFilterMode.ALL.name
                                    selectedSensor = null
                                }
                                "RS41" -> rs41Coordinator.clear()
                                else -> coordinator.clear()
                            }
                            mapFocus = null
                            mapReport = null
                            mapReportKey = null
                            selectedTarget = null
                        },
                    )
                    DropdownMenuItem(
                        text = { Text("Input diagnostics") },
                        onClick = {
                            tools = false
                            iqInfo = true
                        },
                    )
                    DropdownMenuItem(
                        text = { Text("Decoder information") },
                        onClick = {
                            tools = false
                            info = true
                        },
                    )
                }
            }
        },
    ) {
        Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Column(
                Modifier.weight(1f).fillMaxHeight(),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (protocol == "RS41" && !landscape)
                    Text(
                        "Radio %.6f MHz · decoder needs the sonde at RF center"
                            .format(Locale.US, radioFrequencyHz / 1e6),
                        fontSize = 11.sp,
                    )
                feedback?.let { Text(it, fontSize = 12.sp) }
                if (!landscape) resultControls()
                else
                    Text(
                        if (tab == "Packets") "Packets" else decoderEntityLabel(protocol),
                        Modifier.padding(8.dp),
                        style = MaterialTheme.typography.titleMedium,
                    )
                when (if (landscape && tab == "Map") "Targets" else tab) {
                    "Map" -> {
                        ReceivedTargetMap(
                            shownTargets,
                            Modifier.weight(1f),
                            focus = mapFocus,
                            onSelect = { id ->
                                val target = shownTargets.find { it.id == id }
                                selectedTarget = id
                                if (id == mapFocus?.id) detail = mapReport
                                else if (target != null)
                                    showOnMap(stationMapFocus(target), target.lastReport)
                            },
                        )
                        if (protocol == "ADSB")
                            (mapReport as? AdsbPacketReport)?.let { report ->
                                AircraftOnlineSummary(report.event.decoded.icao) { detail = report }
                            }
                    }
                    "Targets" ->
                        LazyColumn(Modifier.weight(1f)) {
                            if (protocol == "ISM") {
                                if (sensors.isEmpty())
                                    item {
                                        Text(
                                            "No sensors yet. Tune 433.920 or 868.300 MHz from settings, or tune the sensor's channel manually."
                                        )
                                    }
                                if (sensors.isNotEmpty() && filteredSensors.isEmpty())
                                    item {
                                        Text(
                                            "No sensors match the current filter or search.",
                                            Modifier.padding(16.dp),
                                        )
                                    }
                                itemsIndexed(filteredSensors, key = { _, t -> t.key }) { _, sensor
                                    ->
                                    CollectionRow(
                                        "${sensor.model} · ID ${sensor.displayId}" +
                                            (sensor.channel?.let { " · CH $it" } ?: ""),
                                        sensorText(sensor),
                                        selected = sensor.key == selectedSensor,
                                        meta =
                                            "Heard sample ${sensor.lastHeard.sample} / ${sensor.lastHeard.source.sampleRate}",
                                        onClick = {
                                            selectedSensor = sensor.key
                                            historyOpen = !landscape
                                        },
                                    ) { dismiss ->
                                        DropdownMenuItem(
                                            text = { Text("Measurements & temperature history") },
                                            onClick = {
                                                dismiss()
                                                selectedSensor = sensor.key
                                                historyOpen = !landscape
                                            },
                                        )
                                        DropdownMenuItem(
                                            text = { Text("Show only this sensor") },
                                            onClick = {
                                                dismiss()
                                                setSensorFilter(
                                                    sensor.key,
                                                    "${sensor.model} · ${sensor.displayId}",
                                                    IsmSensorFilterMode.ONLY,
                                                )
                                            },
                                        )
                                        DropdownMenuItem(
                                            text = { Text("Hide this sensor") },
                                            onClick = {
                                                dismiss()
                                                setSensorFilter(
                                                    sensor.key,
                                                    "${sensor.model} · ${sensor.displayId}",
                                                    IsmSensorFilterMode.EXCLUDE,
                                                )
                                            },
                                        )
                                    }
                                }
                            }
                            if (protocol != "ISM") {
                                if (shownTargets.isEmpty())
                                    item {
                                        Text(
                                            "No decoded ${when(protocol) {"AIS"->"AIS vessels"
"ADSB"->"aircraft"
"RS41"->"radiosondes"
else->"APRS stations"}} yet."
                                        )
                                    }
                                if (shownTargets.isNotEmpty() && filteredTargets.isEmpty())
                                    item {
                                        Text(
                                            "No entities match this search.",
                                            Modifier.padding(16.dp),
                                        )
                                    }
                                itemsIndexed(filteredTargets, key = { _, t -> t.id }) { _, t ->
                                    val report = t.lastReport
                                    DecoderResultRow(
                                        t.name,
                                        t.sonde?.let(::sondeText)
                                            ?: t.aircraft?.let(::aircraftText)
                                            ?: reportText(report),
                                        meta =
                                            t.position?.let {
                                                "${t.protocol.uppercase()} · last position sample ${it.sample} / ${it.source.sampleRate} · ${it.source.sourceId}"
                                            } ?: "No supported position",
                                        selected = selectedTarget == t.id,
                                        onClick = {
                                            selectedTarget = t.id
                                            if (t.position != null)
                                                showOnMap(stationMapFocus(t), report)
                                            else {
                                                mapFocus = null
                                                mapReport = null
                                                mapReportKey = null
                                                detail = report
                                            }
                                        },
                                    ) { dismiss ->
                                        DropdownMenuItem(
                                            text = { Text("Details") },
                                            onClick = {
                                                dismiss()
                                                detail = report
                                            },
                                        )
                                        DropdownMenuItem(
                                            text = { Text("Show on map") },
                                            enabled = t.position != null,
                                            onClick = {
                                                dismiss()
                                                showOnMap(stationMapFocus(t), report)
                                            },
                                        )
                                    }
                                }
                            }
                        }
                    else ->
                        LazyColumn(Modifier.weight(1f)) {
                            if (packets.isEmpty())
                                item {
                                    Text(
                                        if (protocol == "ISM")
                                            "ISM: selected 433 / 868 MHz OOK and FSK weather sensors. No WAV."
                                        else if (protocol == "RS41")
                                            "RS41 · tune the sonde at 400.150–406 MHz. ${eligibleRates(protocol)}"
                                        else if (protocol == "ADSB")
                                            "ADS-B · 1090 MHz IQ. ${eligibleRates(protocol)}"
                                        else if (protocol == "AIS")
                                            "AIS: use the 162.000 MHz profile or compatible IQ replay. No WAV."
                                        else
                                            "Waiting for valid AX.25 frames. APRS uses NFM PCM or original-rate WAV."
                                    )
                                }
                            if (packets.isNotEmpty() && filteredPackets.isEmpty())
                                item {
                                    Text(
                                        "No packets match the current filter or search.",
                                        Modifier.padding(16.dp),
                                    )
                                }
                            itemsIndexed(
                                filteredPackets,
                                key = { _, report -> decoderReportKey(report) },
                            ) { _, report ->
                                DecoderResultRow(
                                    reportTitle(report),
                                    reportText(report),
                                    selected = decoderReportKey(report) == mapReportKey,
                                    meta =
                                        "${report.source.sourceId} · ${report.observedSample} / ${report.source.sampleRate}",
                                    onClick = { detail = report },
                                ) { dismiss ->
                                    if (report is IsmPacketReport) {
                                        val reading = report.event.reading
                                        val label = "${reading.model} · ${reading.displayId}"
                                        DropdownMenuItem(
                                            text = { Text("Show only this sensor") },
                                            onClick = {
                                                dismiss()
                                                setSensorFilter(
                                                    report.event.sensorKey(),
                                                    label,
                                                    IsmSensorFilterMode.ONLY,
                                                )
                                            },
                                        )
                                        DropdownMenuItem(
                                            text = { Text("Hide this sensor") },
                                            onClick = {
                                                dismiss()
                                                setSensorFilter(
                                                    report.event.sensorKey(),
                                                    label,
                                                    IsmSensorFilterMode.EXCLUDE,
                                                )
                                            },
                                        )
                                    }
                                    DropdownMenuItem(
                                        text = { Text("Details") },
                                        onClick = {
                                            dismiss()
                                            detail = report
                                        },
                                    )
                                    if (protocol != "ISM")
                                        DropdownMenuItem(
                                            text = { Text("Show on map") },
                                            enabled = reportMapFocus(report) != null,
                                            onClick = {
                                                dismiss()
                                                showOnMap(reportMapFocus(report, targets), report)
                                            },
                                        )
                                    DropdownMenuItem(
                                        text = { Text("Copy raw frame") },
                                        onClick = {
                                            dismiss()
                                            context
                                                .getSystemService(ClipboardManager::class.java)
                                                .setPrimaryClip(
                                                    ClipData.newPlainText(
                                                        report.protocol,
                                                        reportWire(report),
                                                    )
                                                )
                                        },
                                    )
                                }
                            }
                        }
                }
            }
            if (landscape && protocol != "ISM") {
                Column(
                    Modifier.weight(1.7f).fillMaxHeight(),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Box(Modifier.weight(1f).fillMaxWidth()) {
                        ReceivedTargetMap(
                            shownTargets,
                            Modifier.fillMaxSize(),
                            focus = mapFocus,
                            onSelect = { id ->
                                selectedTarget = id
                                val target = shownTargets.find { it.id == id }
                                if (target != null)
                                    showOnMap(stationMapFocus(target), target.lastReport)
                                else if (id == mapFocus?.id) detail = mapReport
                            },
                        )
                        mapReport?.let { report ->
                            Surface(
                                Modifier.align(Alignment.BottomStart)
                                    .padding(start = 8.dp, end = 8.dp, bottom = 56.dp)
                                    .widthIn(max = 340.dp),
                                color = MaterialTheme.colorScheme.surface.copy(alpha = .95f),
                                tonalElevation = 3.dp,
                            ) {
                                TextButton(onClick = { detail = report }) {
                                    Text(
                                        "${mapFocus?.name.orEmpty()}\n${reportText(report)}",
                                        maxLines = 3,
                                    )
                                }
                            }
                        }
                    }
                    if (protocol == "ADSB")
                        (mapReport as? AdsbPacketReport)?.let { report ->
                            AircraftOnlineSummary(report.event.decoded.icao) { detail = report }
                        }
                    resultControls()
                }
            }
            if (landscape && protocol == "ISM")
                Column(
                    Modifier.weight(1.5f)
                        .fillMaxHeight()
                        .verticalScroll(androidx.compose.foundation.rememberScrollState())
                ) {
                    SensorHistory(
                        filteredSensors.find { it.key == selectedSensor }
                            ?: filteredSensors.firstOrNull()
                    )
                    resultControls()
                }
        }
    }
    if (iqInfo)
        ReceiverPanel("$protocol input diagnostics", fullscreen, onDismiss = { iqInfo = false }) {
            val text =
                "${state.status}\nRetained ${state.reports.size}/$PACKET_HISTORY_LIMIT · input drops ${state.dropped} · evictions ${state.evicted}\n" +
                    iqDiagnosticsText(protocol, state)
            TextButton(
                onClick = {
                    context
                        .getSystemService(ClipboardManager::class.java)
                        .setPrimaryClip(ClipData.newPlainText("IQ input diagnostics", text))
                }
            ) {
                Text("Copy diagnostics")
            }
            androidx.compose.foundation.text.selection.SelectionContainer {
                Text(text, fontSize = 12.sp)
            }
        }
    if (historyOpen)
        ReceiverPanel("Sensor measurements", fullscreen, onDismiss = { historyOpen = false }) {
            SensorHistory(sensors.find { it.key == selectedSensor })
        }
    if (aprsEntry)
        AprsFrequencyPanel(fullscreen, radioFrequencyHz, { aprsEntry = false }) { hz ->
            aprsEntry = false
            onTuneProfile("APRS", hz)
        }
    if (sondeEntry)
        ReceiverPanel("Tune RS41 radiosonde", fullscreen, onDismiss = { sondeEntry = false }) {
            Text("400.150–406 MHz; frequency varies by sonde.")
            OutlinedTextField(
                sondeText,
                onValueChange = {
                    sondeText = it
                    sondeError = null
                },
                label = { Text("Frequency (MHz)") },
                singleLine = true,
                keyboardOptions =
                    androidx.compose.foundation.text.KeyboardOptions(
                        keyboardType = androidx.compose.ui.text.input.KeyboardType.Decimal
                    ),
                isError = sondeError != null,
            )
            sondeError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            FlowRow {
                TextButton(
                    enabled = canTuneProfile,
                    onClick = {
                        runCatching { SondeFrequency.parse(sondeText) }
                            .onSuccess {
                                sondeEntry = false
                                onTuneProfile("RS41", it)
                            }
                            .onFailure { sondeError = it.message }
                    },
                ) {
                    Text("Tune & decode")
                }
                TextButton(
                    enabled = canTuneProfile && SondeFrequency.valid(radioFrequencyHz),
                    onClick = {
                        sondeEntry = false
                        onTuneProfile("RS41", radioFrequencyHz)
                    },
                ) {
                    Text("Center on Radio frequency")
                }
            }
            Text("Frequency saved. If stopped, press Start on Radio to receive.", fontSize = 12.sp)
        }
    if (info)
        ReceiverPanel("Packet decoder information", fullscreen, onDismiss = { info = false }) {
            Text(
                when (protocol) {
                    "AIS" ->
                        "AIS: both channels decode together. Start applies the receiver profile."
                    "ADSB" -> "ADS-B · 1090 MHz IQ. ${eligibleRates(protocol)}"
                    "RS41" ->
                        "RS41: altitude is ellipsoid height. Temperature, humidity and pressure unavailable."
                    "ISM" -> "433 / 868 MHz OOK and FSK. IDs may change after battery replacement."
                    else -> "APRS 1200: NFM or WAV input."
                }
            )
            if (protocol == "AIS" || protocol == "ADSB")
                Text("Targets may be incomplete or stale. Not for navigation.")
            Text("Last 100 packets. Closing keeps decoding active.")
        }
    detail?.let { report ->
        ReceiverPanel(reportTitle(report), fullscreen, onDismiss = { detail = null }) {
            Text(reportTitle(report))
            Text(reportText(report))
            if (report is AdsbPacketReport) AircraftOnlineCard(report.event.decoded.icao)
            Text(
                "Source ${report.source.sourceId} · ${report.source.segmentId}\nSample ${report.observedSample} at ${report.source.sampleRate} ${if(report.protocol!="aprs") "complex IQ/s" else "PCM/s"}\nUTC ${report.source.utcMillis(report.observedSample) ?: "unknown (sample time only)"}",
                fontSize = 12.sp,
            )
            Text("RF center ${report.source.hardwareCenterHz ?: "unknown"} Hz", fontSize = 12.sp)
            Text(reportInformation(report), fontSize = 12.sp)
            Text(
                "${if(report.protocol=="ism") "Received sensor bits (see bit count)" else if(report.protocol=="rs41") "Received RS41 frame (before FEC repair)" else if(report.protocol=="adsb") "Mode S frame (parity included)" else "Raw frame (FCS included)"}:\n${reportWire(report)}",
                fontSize = 11.sp,
            )
        }
    }
}
