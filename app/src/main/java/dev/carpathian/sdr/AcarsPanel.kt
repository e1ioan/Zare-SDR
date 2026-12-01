package dev.carpathian.sdr

import android.content.ClipData
import android.content.ClipboardManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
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
import androidx.core.content.edit
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.carpathian.sdr.core.FrequencyInput
import dev.carpathian.sdr.core.decoders.*
import dev.carpathian.sdr.core.decoders.acars.*
import kotlinx.coroutines.*
import org.json.JSONObject

internal fun acarsVisible(text: String) =
    text
        .map { char -> if (char.code in 32..126) char.toString() else "\\x%02x".format(char.code) }
        .joinToString("")

internal fun acarsJson(block: AcarsBlock) =
    JSONObject().apply {
        put("protocol", block.protocol)
        put("source", block.source.sourceId)
        put("segment", block.source.segmentId)
        put("receptionUtcMillis", block.source.utcMillis(block.observedSample) ?: JSONObject.NULL)
        put("hardwareCenterHz", block.source.hardwareCenterHz ?: JSONObject.NULL)
        put("channelOffsetHz", block.source.channelOffsetHz ?: JSONObject.NULL)
        put("sampleRate", block.source.sampleRate)
        put("observedSample", block.observedSample)
        put("rawHex", block.rawBytes.joinToString("") { "%02x".format(it.toInt() and 255) })
        put("address", block.address)
        put("label", block.label)
        put("acknowledgement", block.acknowledgement)
        put("body", block.body)
        put("terminator", block.terminator)
        put("downlink", block.downlink)
        put("blockId", block.blockId.toString())
        put("mode", block.mode.toString())
        put("text", block.text)
        put("messageNumber", block.messageNumber ?: JSONObject.NULL)
        put("flightId", block.flightId ?: JSONObject.NULL)
        put("moreBlocks", block.moreBlocks)
        put("validation", "BCS and odd parity")
    }

internal fun acarsBlock(report: PacketReport): AcarsBlock =
    when (report) {
        is AcarsIqReport -> report.block
        is AcarsBlock -> report
        else -> error("Unsupported ACARS report")
    }

internal fun acarsChannel(report: PacketReport): Long? =
    when (report) {
        is AcarsIqReport -> report.channelHz
        else -> report.source.hardwareCenterHz?.let { it + (report.source.channelOffsetHz ?: 0) }
    }

internal fun acarsJson(report: PacketReport): JSONObject =
    acarsJson(acarsBlock(report)).apply {
        put("source", report.source.sourceId)
        put("segment", report.source.segmentId)
        put("sampleRate", report.source.sampleRate)
        put("observedSample", report.observedSample)
        put("hardwareCenterHz", report.source.hardwareCenterHz ?: JSONObject.NULL)
        put("channelHz", acarsChannel(report) ?: JSONObject.NULL)
        if (report is AcarsIqReport) {
            put("sampleUnit", "complex")
            put("channelOffsetHz", report.channelOffsetHz)
            put("receptionUtcMillis", report.receptionUtcMillis ?: JSONObject.NULL)
            put("signalSampleTwice", report.signalSampleTwice)
            put(
                "estimatedFixedDelayComplexSamples",
                (report.observedSample * 2 - report.signalSampleTwice) / 2.0,
            )
        } else put("sampleUnit", "mono PCM")
    }

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun AcarsPanel(
    coordinator: AcarsCoordinator,
    fullscreen: Boolean,
    onDismiss: () -> Unit,
    onStart: (String) -> Unit,
    onStop: () -> Unit,
) {
    val state by coordinator.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val activePreset by coordinator.preset.collectAsStateWithLifecycle()
    val legacy by coordinator.legacyMode.collectAsStateWithLifecycle()
    var frequency by rememberSaveable {
        mutableStateOf(
            context.getSharedPreferences("radio", 0).getString("acarsFrequency", "131.550")
                ?: "131.550"
        )
    }
    val audio by coordinator.inputIsPcm.collectAsStateWithLifecycle()
    var chosen by rememberSaveable { mutableStateOf(if (legacy) "single" else activePreset.id) }
    var chooser by remember { mutableStateOf(false) }
    var channel by rememberSaveable { mutableStateOf<Long?>(null) }
    var diagnostics by remember { mutableStateOf(false) }
    val candidate = AviationPresets.acars.firstOrNull { it.id == chosen } ?: activePreset
    var query by rememberSaveable { mutableStateOf("") }
    var search by rememberSaveable { mutableStateOf(false) }
    var settings by rememberSaveable { mutableStateOf(false) }
    var tools by remember { mutableStateOf(false) }
    var channelMenu by remember { mutableStateOf(false) }
    val packets =
        state.reports.filter { report ->
            val block = acarsBlock(report)
            (channel == null || acarsChannel(report) == channel) &&
                decoderMatches(
                    query,
                    block.address,
                    block.flightId.orEmpty(),
                    acarsVisible(block.text),
                    block.label,
                )
        }
    var filterPlan by rememberSaveable { mutableStateOf(if (legacy) "single" else activePreset.id) }
    LaunchedEffect(activePreset.id, legacy) {
        val currentPlan = if (legacy) "single" else activePreset.id
        if (filterPlan != currentPlan) {
            chosen = currentPlan
            channel = null
            filterPlan = currentPlan
        }
    }
    var error by remember { mutableStateOf<String?>(null) }
    var focusedKey by rememberSaveable { mutableStateOf<String?>(null) }
    var selected by remember { mutableStateOf<PacketReport?>(null) }
    var exported by remember { mutableStateOf<List<PacketReport>>(emptyList()) }
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()
    var seenNewest by rememberSaveable(channel, query) { mutableStateOf<String?>(null) }
    val newest = packets.lastOrNull()?.let { decoderReportKey(it) }
    val atTop by remember {
        derivedStateOf {
            listState.firstVisibleItemIndex == 0 && listState.firstVisibleItemScrollOffset == 0
        }
    }
    LaunchedEffect(newest, atTop) { if (atTop) seenNewest = newest }
    val export =
        rememberLauncherForActivityResult(
            ActivityResultContracts.CreateDocument("application/x-ndjson")
        ) { uri ->
            val copy = exported
            exported = emptyList()
            if (uri != null)
                scope.launch {
                    runCatching {
                            withContext(Dispatchers.IO) {
                                checkNotNull(context.contentResolver.openOutputStream(uri))
                                    .bufferedWriter()
                                    .use { writer ->
                                        copy.forEach { writer.appendLine(acarsJson(it).toString()) }
                                    }
                            }
                        }
                        .onFailure { error = "Export failed: ${it.message}" }
                }
        }
    fun startPlan(planId: String, mhz: String): Boolean {
        if (!RadioService.radio.userCommands.allows()) return false
        return runCatching { acarsStartRequest(planId, mhz) }
            .fold(
                onSuccess = { request ->
                    if (planId == "single")
                        context.getSharedPreferences("radio", 0).edit {
                            putString("acarsFrequency", mhz)
                        }
                    error = null
                    onStart(request)
                    true
                },
                onFailure = {
                    error = it.message ?: "Invalid ACARS preset"
                    false
                },
            )
    }
    val decoderLandscapeValue = decoderLandscape()
    val transport: @Composable () -> Unit = {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(
                if (decoderLandscape())
                    (if (audio) "AM audio"
                    else
                        activePreset.label +
                            "\nPlan %.3f MHz"
                                .format(java.util.Locale.US, activePreset.centerHz / 1e6))
                else state.status + (state.source?.let { " · $it" } ?: ""),
                Modifier.weight(1f),
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 2,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
            )
            if (decoderLandscape())
                Switch(
                    state.enabled,
                    onCheckedChange = { enabled ->
                        if (enabled)
                            startPlan(
                                if (legacy) "single" else activePreset.id,
                                context
                                    .getSharedPreferences("radio", 0)
                                    .getString("acarsFrequency", "131.550") ?: "131.550",
                            )
                        else onStop()
                    },
                    enabled = radioControlsUnlocked(),
                    modifier = Modifier.semantics { contentDescription = "Enable ACARS decoder" },
                )
            else if (state.enabled)
                FilledTonalButton(onClick = onStop, enabled = radioControlsUnlocked()) {
                    Text("Stop")
                }
            else
                FilledTonalButton(
                    onClick = {
                        startPlan(
                            if (legacy) "single" else activePreset.id,
                            context
                                .getSharedPreferences("radio", 0)
                                .getString("acarsFrequency", "131.550") ?: "131.550",
                        )
                    },
                    enabled = radioControlsUnlocked(),
                ) {
                    Text("Start")
                }
        }
    }
    val presetSummary: @Composable () -> Unit = {
        TextButton(
            onClick = {
                chosen = if (legacy) "single" else activePreset.id
                frequency =
                    context.getSharedPreferences("radio", 0).getString("acarsFrequency", "131.550")
                        ?: "131.550"
                error = null
                settings = true
            }
        ) {
            Column(Modifier.fillMaxWidth()) {
                Text(
                    if (audio) "Single channel · AM audio ▾"
                    else "${activePreset.label} · ${activePreset.channelsHz.size} channels ▾",
                    style = MaterialTheme.typography.titleMedium,
                )
                if (!audio)
                    Text(
                        "Plan capture %.3f MHz · %.3f MS/s"
                            .format(
                                java.util.Locale.US,
                                activePreset.centerHz / 1e6,
                                activePreset.sampleRate / 1e6,
                            ),
                        style = MaterialTheme.typography.bodySmall,
                    )
            }
        }
        HorizontalDivider()
    }
    val resultControls: @Composable () -> Unit = {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f)) {
                TextButton(onClick = { channelMenu = true }) {
                    Text(
                        channel?.let { "%.3f MHz ▾".format(java.util.Locale.US, it / 1e6) }
                            ?: "All channels ▾"
                    )
                }
                DropdownMenu(channelMenu, { channelMenu = false }) {
                    DropdownMenuItem(
                        text = { Text("All channels") },
                        onClick = {
                            channel = null
                            channelMenu = false
                        },
                    )
                    (activePreset.channelsHz + state.reports.mapNotNull { acarsChannel(it) })
                        .distinct()
                        .sorted()
                        .forEach { hz ->
                            DropdownMenuItem(
                                text = {
                                    Text(
                                        "%.3f MHz (%d)"
                                            .format(
                                                java.util.Locale.US,
                                                hz / 1e6,
                                                state.reports.count { acarsChannel(it) == hz },
                                            )
                                    )
                                },
                                onClick = {
                                    channel = hz
                                    channelMenu = false
                                },
                            )
                        }
                }
            }
            Text("${packets.size} messages", style = MaterialTheme.typography.bodySmall)
            IconButton(
                onClick = {
                    search = !search
                    if (!search) query = ""
                },
                modifier = Modifier.semantics { contentDescription = "Search ACARS messages" },
            ) {
                Icon(painterResource(R.drawable.ic_decoder_search), contentDescription = null)
            }
        }
        if (search)
            OutlinedTextField(
                query,
                { query = it },
                Modifier.fillMaxWidth(),
                label = { Text("Flight, address or text") },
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
    val messageResults: @Composable ColumnScope.() -> Unit = {
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        if (!atTop && newest != seenNewest)
            TextButton(
                onClick = {
                    scope.launch {
                        listState.scrollToItem(0)
                        seenNewest = newest
                    }
                }
            ) {
                Text("New messages · show latest")
            }
        LazyColumn(Modifier.weight(1f), state = listState) {
            if (packets.isEmpty())
                item {
                    Text(
                        if (state.reports.isEmpty())
                            "No validated ACARS messages yet. Choose a preset and Start, or use compatible replay."
                        else "No messages match this filter.",
                        Modifier.padding(16.dp),
                    )
                }
            items(
                packets.asReversed(),
                key = {
                    decoderReportKey(it) + "|" + acarsChannel(it) + "|" + acarsBlock(it).blockId
                },
            ) { report ->
                val block = acarsBlock(report)
                val frequency =
                    acarsChannel(report)?.let { "%.3f MHz".format(java.util.Locale.US, it / 1e6) }
                        ?: "Audio · RF unknown"
                DecoderResultRow(
                    acarsVisible(block.flightId?.takeIf { it.isNotBlank() } ?: block.address) +
                        " · $frequency",
                    acarsVisible(block.text).ifBlank {
                        "Validated control / unsupported text block"
                    },
                    meta =
                        "${block.address} · label ${acarsVisible(block.label)} · ${report.source.sourceId} · sample ${report.observedSample}",
                    onClick = {
                        if (decoderLandscapeValue) focusedKey = decoderReportKey(report)
                        else selected = report
                    },
                ) { dismiss ->
                    DropdownMenuItem(
                        text = { Text("Details") },
                        onClick = {
                            dismiss()
                            selected = report
                        },
                    )
                    DropdownMenuItem(
                        text = { Text("Copy raw block") },
                        onClick = {
                            dismiss()
                            context
                                .getSystemService(ClipboardManager::class.java)
                                .setPrimaryClip(
                                    ClipData.newPlainText("ACARS", acarsJson(report).toString())
                                )
                        },
                    )
                }
            }
        }
    }
    DecoderWorkspace(
        "ACARS",
        fullscreen,
        onDismiss,
        status = transport,
        actions = {
            IconButton(
                onClick = {
                    chosen = if (legacy) "single" else activePreset.id
                    frequency =
                        context
                            .getSharedPreferences("radio", 0)
                            .getString("acarsFrequency", "131.550") ?: "131.550"
                    error = null
                    settings = true
                },
                modifier = Modifier.semantics { contentDescription = "ACARS settings" },
            ) {
                Icon(painterResource(R.drawable.ic_decoder_settings), contentDescription = null)
            }
            Box {
                IconButton(
                    onClick = { tools = true },
                    modifier = Modifier.semantics { contentDescription = "ACARS actions" },
                ) {
                    Icon(painterResource(R.drawable.ic_decoder_more), contentDescription = null)
                }
                DropdownMenu(tools, { tools = false }) {
                    DropdownMenuItem(
                        text = { Text("Input diagnostics") },
                        onClick = {
                            tools = false
                            diagnostics = true
                        },
                    )
                    DropdownMenuItem(
                        text = { Text("Export shown messages (${packets.size})") },
                        enabled = packets.isNotEmpty(),
                        onClick = {
                            tools = false
                            exported = packets
                            export.launch("Zare-ACARS.ndjson")
                        },
                    )
                    DropdownMenuItem(
                        text = { Text("Clear message history") },
                        onClick = {
                            tools = false
                            coordinator.clear()
                        },
                    )
                }
            }
        },
    ) {
        Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (decoderLandscape()) {
                DecoderLandscapeBody(
                    Modifier.weight(1f),
                    results = { bodyModifier ->
                        Column(bodyModifier) {
                            Text(
                                "Messages",
                                Modifier.padding(8.dp),
                                style = MaterialTheme.typography.titleMedium,
                            )
                            messageResults()
                        }
                    },
                ) {
                    Column(
                        Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        presetSummary()
                        Text(state.status, style = MaterialTheme.typography.bodySmall)
                        val focused =
                            packets.lastOrNull { decoderReportKey(it) == focusedKey }
                                ?: packets.lastOrNull()
                        AcarsSelectionSummary(focused) { selected = focused }
                        resultControls()
                    }
                }
            } else {
                presetSummary()
                resultControls()
                messageResults()
            }
        }
    }
    if (settings)
        ReceiverPanel("ACARS settings", fullscreen, onDismiss = { settings = false }) {
            if (audio) Text("Single-channel AM audio · original sample rate")
            Box {
                TextButton(
                    enabled = state.source?.startsWith("wav-") != true,
                    onClick = { chooser = true },
                ) {
                    Text(
                        if (state.source?.startsWith("wav-") == true) "Single-channel WAV"
                        else if (chosen == "single") "Single channel · AM audio ▾"
                        else "${candidate.label} · ${candidate.channelsHz.size} channels ▾"
                    )
                }
                DropdownMenu(chooser, onDismissRequest = { chooser = false }) {
                    AviationPresets.acars.forEach { preset ->
                        DropdownMenuItem(
                            text = { Text("${preset.label} · ${preset.channelsHz.size}") },
                            onClick = {
                                chosen = preset.id
                                chooser = false
                            },
                        )
                    }
                    DropdownMenuItem(
                        text = { Text("Single channel · AM audio") },
                        onClick = {
                            chosen = "single"
                            chooser = false
                        },
                    )
                }
            }
            if (chosen == "single")
                OutlinedTextField(
                    frequency,
                    { frequency = it },
                    label = { Text("Frequency (MHz)") },
                    singleLine = true,
                )
            if (!audio && chosen != "single")
                Text(
                    "Capture %.3f MHz · %.3f MS/s"
                        .format(
                            java.util.Locale.US,
                            candidate.centerHz / 1e6,
                            candidate.sampleRate / 1e6,
                        )
                )

            Text(
                "Preset changes apply only when you press Apply & start. Message filters never change reception.",
                style = MaterialTheme.typography.bodySmall,
            )
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            Button(
                onClick = { if (startPlan(chosen, frequency)) settings = false },
                enabled = radioControlsUnlocked(),
            ) {
                Text("Apply & start")
            }
        }
    if (diagnostics)
        ReceiverPanel("ACARS IQ diagnostics", fullscreen, onDismiss = { diagnostics = false }) {
            Text(
                "${state.status} · retained ${state.reports.size}/100 · input drops ${state.dropped} · evictions ${state.evicted}"
            )
            val route by coordinator.poolRoute.collectAsStateWithLifecycle()
            SelectionContainer {
                val pool = route
                if (pool == null) {
                    Text(iqDiagnosticsText("ACARS", state))
                } else
                    key(pool) {
                        val snapshot by pool.diagnostics.collectAsStateWithLifecycle()
                        Text(acarsPoolDiagnosticsText(state, snapshot))
                    }
            }
        }
    selected?.let { report ->
        val block = acarsBlock(report)
        ReceiverPanel("ACARS block", fullscreen, onDismiss = { selected = null }) {
            SelectionContainer {
                Text(
                    acarsVisible(
                            "Address ${block.address}\nMode ${block.mode}\nLabel ${block.label}\nBlock ${block.blockId}\nACK code ${block.acknowledgement}\nMessage ${block.messageNumber.orEmpty()}\nFlight ${block.flightId.orEmpty()}\n${if(block.moreBlocks) "ETB · more blocks follow" else "ETX · end of block"}\nBCS and odd parity validated\n${block.body}"
                        )
                        .replace("\\x0a", "\n") + "\n" + acarsJson(report).toString(2)
                )
            }
        }
    }
}
