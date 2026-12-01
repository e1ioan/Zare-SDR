package dev.carpathian.sdr

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@Composable
internal fun BalloonWorkspace(
    fullscreen: Boolean,
    frequencyHz: Long,
    onDismiss: () -> Unit,
    onEnabled: (Boolean) -> Unit,
) {
    val host = BalloonRuntime.host
    val view by host.state.collectAsStateWithLifecycle()
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var modeMenu by remember { mutableStateOf(false) }
    var diagnostics by rememberSaveable { mutableStateOf(false) }
    DecoderWorkspace(
        "Balloon",
        fullscreen,
        onDismiss,
        actions = {
            Box {
                TextButton(onClick = { modeMenu = true }, enabled = radioControlsUnlocked()) {
                    Text("Mode: ${BalloonMode.label(view.profile)} ▾")
                }
                DropdownMenu(expanded = modeMenu, onDismissRequest = { modeMenu = false }) {
                    BalloonMode.menu.forEach { mode ->
                        DropdownMenuItem(
                            text = { Text(BalloonMode.label(mode)) },
                            onClick = {
                                modeMenu = false
                                RadioService.radio.userCommands.run { host.profile(mode) }
                            },
                        )
                    }
                }
            }
        },
        status = { DecoderStatus(view.status, view.enabled, onEnabled) },
    ) {
        Text("Listening · ${"%.6f".format(java.util.Locale.US, frequencyHz / 1e6)} MHz")
        if (view.enabled && view.profile == BalloonMode.AUTO && view.eligibleMask >= 0)
            BalloonMode.exclusions(view.eligibleMask).takeIf { it.isNotBlank() }?.let { Text(it) }
        DecoderTabs(listOf("Images", "Telemetry", "Map"), tab) { tab = it }
        if (view.admissionPaused)
            Text(
                "Image admission paused: save failed. ${view.pausedPackets} packets not admitted. Retry after freeing storage.",
                color = MaterialTheme.colorScheme.error,
            )
        if (view.saveError.isNotBlank())
            Text(view.saveError, color = MaterialTheme.colorScheme.error)
        if (view.ssdvLimited > 0)
            Text(
                "Image assembly capacity: ${view.ssdvLimited} packets refused",
                color = MaterialTheme.colorScheme.error,
            )
        if (view.storageWarning.isNotBlank())
            Text(view.storageWarning, color = MaterialTheme.colorScheme.error)
        if (view.pendingSaves > 0)
            TextButton(onClick = host::retrySaves) {
                Text("Retry ${view.pendingSaves} unsaved images")
            }
        TextButton(onClick = { diagnostics = !diagnostics }) {
            Text("${if (diagnostics) "▾" else "▸"} Diagnostics")
        }
        if (diagnostics) BalloonDiagnostics(view)
        when (tab) {
            0 -> {
                TextButton(onClick = host::showWindow) { Text("Show live SSDV popup") }
                Text(view.imageLabel.ifBlank { "Waiting for verified SSDV packets" })
                view.image?.let {
                    Image(it.asImageBitmap(), view.imageLabel, Modifier.fillMaxWidth().weight(1f))
                }
                Text("Complete and partial images are saved in Library → Images.")
            }
            1 ->
                LazyColumn(Modifier.weight(1f)) {
                    item { Text("Balloon telemetry · unsupported types ${view.unsupported}") }
                    items(view.messages.asReversed()) {
                        Text(it, Modifier.padding(vertical = 6.dp))
                    }
                }
            2 -> ReceivedTargetMap(view.targets, Modifier.fillMaxWidth().weight(1f), onSelect = {})
        }
    }
}

@Composable
private fun BalloonDiagnostics(view: BalloonView) {
    if (view.workerStats.size != 9) {
        Text("No measurements for this session")
        return
    }
    val s = view.workerStats
    fun cpu(value: Double?) =
        value?.let { "%.1f%%".format(java.util.Locale.US, it) }
            ?: if (view.diagnosticsRunning) "measuring" else "not measured"
    Text(
        "${if (view.diagnosticsRunning) "Live" else "Final summary (last measured interval)"} · ${view.diagnosticsPhase}"
    )
    Text(
        "Balloon workers: ${cpu(view.workerCpuPercent)} · Whole app: ${cpu(view.processCpuPercent)} · 100% = one core"
    )
    Text(
        "Output overflow ${s[0]} blocks / ${s[1]} samples · stale ${s[2]} · rejected ${s[3]} · gaps ${s[4]} · known missing ${s[5]} samples · worker failures ${s[6]}"
    )
    val m = view.stats
    if (m.size == 10)
        Text(
            "Packets ${m[0]} · CRC rejected ${m[1]} · FEC errors ${m[2]} · parity unconverged ${m[3]} · SSDV rejected ${view.ssdvRejected}"
        )
}
