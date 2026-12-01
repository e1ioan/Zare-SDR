package dev.carpathian.sdr

import android.content.ClipData
import android.content.ClipboardManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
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
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.carpathian.sdr.core.decoders.voice.*
import kotlinx.coroutines.*
import kotlinx.coroutines.launch

@Composable
fun DmrPanel(
    coordinator: DmrCoordinator,
    fullscreen: Boolean,
    onDismiss: () -> Unit,
    onEnabled: (Boolean) -> Unit,
    audioState: RadioState? = null,
) {
    val state by coordinator.state.collectAsStateWithLifecycle()
    val calls by coordinator.calls.collectAsStateWithLifecycle()
    val unread by coordinator.unread.collectAsStateWithLifecycle()
    val unlocked = radioControlsUnlocked()
    val review by coordinator.unverifiedFrames.collectAsStateWithLifecycle()
    val messages by coordinator.messages.collectAsStateWithLifecycle()
    var mapVisible by remember { mutableStateOf(false) }
    var mapReport by remember { mutableStateOf<DmrPacketReport?>(null) }
    fun showMap(report: DmrPacketReport?) {
        mapReport = report
        mapVisible = true
    }
    var page by rememberSaveable { mutableIntStateOf(0) }
    LifecycleStartEffect(page) {
        val release = if (page < 4) coordinator.viewPage(page) else ({})
        onStopOrDispose { release() }
    }
    LaunchedEffect(state.options.showUnverifiedFrames) {
        if (!state.options.showUnverifiedFrames && page == 4) page = 0
    }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var target by
        remember(state.options.target) {
            mutableStateOf(if (state.options.target == 0L) "" else state.options.target.toString())
        }
    var error by remember { mutableStateOf<String?>(null) }
    var settings by rememberSaveable { mutableStateOf(false) }
    var tools by remember { mutableStateOf(false) }
    var signaling by remember { mutableStateOf(false) }
    var iqInfo by remember { mutableStateOf(false) }
    var exported by remember { mutableStateOf("") }
    val export =
        rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/csv")) { uri
            ->
            if (uri != null)
                scope.launch {
                    runCatching {
                            withContext(Dispatchers.IO) {
                                requireNotNull(context.contentResolver.openOutputStream(uri)).use {
                                    it.write(exported.toByteArray(Charsets.UTF_8))
                                }
                            }
                        }
                        .onFailure { error = it.message ?: "Export failed" }
                }
        }
    fun exportCalls() {
        exported = dmrCallsCsv(calls)
        export.launch("Zare-DMR-calls.csv")
    }
    DecoderWorkspace(
        "DMR",
        fullscreen,
        onDismiss,
        status = {
            DmrStatusStrip(state, audioState, calls, onEnabled, onDiagnostics = { iqInfo = true })
        },
        actions = {
            IconButton(
                onClick = { settings = true },
                modifier = Modifier.semantics { contentDescription = "DMR settings and filters" },
            ) {
                Icon(painterResource(R.drawable.ic_decoder_settings), contentDescription = null)
            }
            Box {
                IconButton(
                    onClick = { tools = true },
                    modifier = Modifier.semantics { contentDescription = "DMR actions" },
                ) {
                    Icon(painterResource(R.drawable.ic_decoder_more), contentDescription = null)
                }
                DropdownMenu(tools, onDismissRequest = { tools = false }) {
                    DropdownMenuItem(
                        text = { Text("DMR signaling") },
                        onClick = {
                            tools = false
                            signaling = true
                        },
                    )
                    DropdownMenuItem(
                        text = { Text("IQ input diagnostics") },
                        onClick = {
                            tools = false
                            iqInfo = true
                        },
                    )
                    DropdownMenuItem(
                        text = { Text("Clear data history") },
                        onClick = {
                            tools = false
                            coordinator.clearMessages()
                            mapVisible = false
                            mapReport = null
                        },
                    )
                    DropdownMenuItem(
                        text = { Text("Export calls") },
                        enabled = calls.calls.isNotEmpty(),
                        onClick = {
                            tools = false
                            exportCalls()
                        },
                    )
                    DropdownMenuItem(
                        text = { Text("Clear call history") },
                        onClick = {
                            tools = false
                            coordinator.clearCallHistory()
                        },
                    )
                }
            }
        },
    ) {
        Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            val tabs: @Composable () -> Unit = {
                DecoderTabs(
                    listOf("Voice", "Messages", "Stations", "Locations") +
                        if (state.options.showUnverifiedFrames) listOf("Unverified")
                        else emptyList(),
                    page.coerceAtMost(if (state.options.showUnverifiedFrames) 4 else 3),
                    unread + listOf(0),
                ) {
                    page = it
                }
            }
            val data: @Composable (Modifier) -> Unit = { bodyModifier ->
                if (page == 4 && state.options.showUnverifiedFrames)
                    DmrUnverifiedContent(
                        review,
                        fullscreen,
                        coordinator::clearUnverified,
                        bodyModifier,
                    )
                else if (page == 3)
                    DmrLocationsContent(messages, fullscreen, ::showMap, bodyModifier)
                else
                    DmrMessagesContent(
                        messages,
                        page == 2,
                        fullscreen,
                        coordinator::deleteMessage,
                        bodyModifier,
                        onMap = { showMap(it) },
                    )
            }
            if (decoderLandscape()) {
                DmrVoiceContent(
                    state,
                    calls,
                    fullscreen,
                    Modifier.weight(1f).fillMaxWidth(),
                    onSettings = { settings = true },
                    controls = tabs,
                    results = if (page == 0) null else data,
                )
            } else {
                tabs()
                if (page == 0)
                    DmrVoiceContent(
                        state,
                        calls,
                        fullscreen,
                        Modifier.weight(1f).fillMaxWidth(),
                        onSettings = { settings = true },
                    )
                else data(Modifier.weight(1f).fillMaxWidth())
            }
            ExternalVoiceAvailabilityNotice()
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            state.failure?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        }
    }
    if (settings)
        ReceiverPanel("DMR settings & filters", fullscreen, onDismiss = { settings = false }) {
            Text(
                if (!BuildConfig.DMR_VOICE_ENABLED) "Conventional DMR · calls, data and saved keys"
                else if (state.options.ignorePrivacyMute) "Conventional DMR · privacy mute bypassed"
                else "Repeater / handheld DMR · clear + keyed BP / ARC4 / AES",
                style = MaterialTheme.typography.bodySmall,
            )
            Row {
                listOf("Auto", "Slot 1", "Slot 2").forEachIndexed { slot, name ->
                    FilterChip(
                        state.options.slot == slot,
                        { coordinator.choose(state.options.copy(slot = slot)) },
                        { Text(name) },
                        Modifier.padding(end = 6.dp),
                        enabled = unlocked,
                    )
                }
            }
            if (BuildConfig.DMR_VOICE_ENABLED) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                ) {
                    Text("Ignore privacy mute (test only)", Modifier.weight(1f))
                    Switch(
                        checked = state.options.ignorePrivacyMute,
                        onCheckedChange = {
                            coordinator.choose(state.options.copy(ignorePrivacyMute = it))
                        },
                        enabled = state.enabled && unlocked,
                    )
                }
                if (state.options.ignorePrivacyMute)
                    Text(
                        "Test override active. Protected audio may be unintelligible. Resets when DMR or the source stops.",
                        color = MaterialTheme.colorScheme.error,
                    )
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("Show unverified frames", Modifier.weight(1f))
                Switch(
                    state.options.showUnverifiedFrames,
                    { coordinator.choose(state.options.copy(showUnverifiedFrames = it)) },
                    enabled = unlocked,
                )
            }
            Text(
                "Separate review only. Failed checks never drive decoded results or automatic actions.",
                style = MaterialTheme.typography.bodySmall,
            )
            coordinator.autoRecorder?.let { recorder ->
                val autoMode by recorder.mode.collectAsState()
                val autoStatus by recorder.status.collectAsState()
                var autoMenu by remember { mutableStateOf(false) }
                Box {
                    TextButton(onClick = { autoMenu = true }, enabled = unlocked) {
                        Text("Auto IQ · " + listOf("Off", "Clear calls", "All calls")[autoMode])
                    }
                    DropdownMenu(autoMenu, { autoMenu = false }) {
                        listOf("Off", "Clear calls", "All calls").forEachIndexed { i, label ->
                            DropdownMenuItem(
                                text = { Text(label) },
                                onClick = {
                                    recorder.choose(i)
                                    autoMenu = false
                                },
                            )
                        }
                    }
                }
                if (autoMode != 0 || autoStatus.startsWith("Auto IQ stopped")) {
                    Text(autoStatus, style = MaterialTheme.typography.bodySmall)
                    Text(
                        "Native SigMF IQ · 2 s before / 3 s after · up to 60 s per clip · 1 GiB limit",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
            DmrSessionKeyControl(coordinator, state, audioState, fullscreen, unlocked) {
                error = it
            }
            var colors by remember { mutableStateOf(false) }
            Box {
                TextButton(onClick = { colors = true }, enabled = unlocked) {
                    Text("Color code: ${state.options.color.takeIf { it >= 0 } ?: "All"} ▾")
                }
                DropdownMenu(colors, { colors = false }) {
                    (-1..15).forEach { color ->
                        DropdownMenuItem(
                            text = { Text(if (color < 0) "All" else color.toString()) },
                            onClick = {
                                colors = false
                                coordinator.choose(state.options.copy(color = color))
                            },
                        )
                    }
                }
            }
            OutlinedTextField(
                target,
                { if (it.length <= 8 && it.all(Char::isDigit)) target = it },
                label = { Text("Destination filter · blank = all") },
                singleLine = true,
                enabled = unlocked,
            )
            TextButton(
                enabled = unlocked,
                onClick = {
                    val value = if (target.isBlank()) 0L else target.toLongOrNull()
                    if (value == null || value !in 0..16777215L)
                        error = "Destination must be 1–16777215, or blank"
                    else {
                        error = null
                        coordinator.choose(state.options.copy(target = value))
                    }
                },
            ) {
                Text("Apply filter")
            }
        }
    if (mapVisible) DmrMapPanel(messages.targets, mapReport, fullscreen) { mapVisible = false }
    if (signaling) DmrSignallingPanel(state, fullscreen) { signaling = false }
    if (iqInfo)
        ReceiverPanel("DMR IQ input diagnostics", fullscreen, onDismiss = { iqInfo = false }) {
            val text = dmrIqDiagnosticsText(state, audioState)
            TextButton(
                onClick = {
                    context
                        .getSystemService(ClipboardManager::class.java)
                        .setPrimaryClip(ClipData.newPlainText("IQ input diagnostics", text))
                }
            ) {
                Text("Copy diagnostics")
            }
            SelectionContainer { Text(text, fontSize = 12.sp) }
        }
}
