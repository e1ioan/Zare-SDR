package dev.carpathian.sdr

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.edit
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.carpathian.sdr.core.Channel
import dev.carpathian.sdr.core.StationPreset

/** Keep receiver presentation current independently of whether the controls popup is visible. */
@Composable
internal fun FavoriteScanViewSync(onApplied: (ChannelRecallReceipt) -> Unit) {
    val scan by RadioService.scanner.state.collectAsStateWithLifecycle()
    val applyLatest by rememberUpdatedState(onApplied)
    LaunchedEffect(scan.applied, scan.active) { if (scan.active) scan.receipt?.let(applyLatest) }
}

/** Popup content only. Dismissal has no ownership of the service scan. */
@Composable
internal fun FavoriteScanControls(
    favorites: List<Channel>,
    busy: Boolean,
    preset: () -> StationPreset,
    beforeStart: () -> Unit,
) {
    val context = LocalContext.current
    val prefs = remember(context) { context.getSharedPreferences("favorite-scan", 0) }
    var options by remember { mutableStateOf(readFavoriteScanOptions(prefs)) }
    var settings by remember { mutableStateOf(false) }
    var details by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val scan by RadioService.scanner.state.collectAsStateWithLifecycle()
    val radio by RadioService.radio.state.collectAsStateWithLifecycle()
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        if (!scan.active) {
            TextButton(
                enabled =
                    !busy &&
                        !radio.tuningLocked &&
                        radio.running &&
                        !radio.replay &&
                        !radio.simulated &&
                        !radio.capturing &&
                        !radio.audioRecording &&
                        !radio.audioFinalizing &&
                        favorites.isNotEmpty(),
                onClick = {
                    runCatching {
                            val base = preset()
                            // Exactly one Undo snapshot, never one per automatic hop.
                            RadioService.scanner.start(favorites, options, base, beforeStart)
                        }
                        .onFailure { error = it.message ?: "Cannot start scan" }
                },
            ) {
                Text("Scan favorites")
            }
        } else {
            TextButton(
                enabled = scan.ready,
                onClick = {
                    RadioService.scanner.command(
                        if (scan.manualHold) ScanCommand.RESUME else ScanCommand.HOLD
                    )
                },
            ) {
                Text(if (scan.manualHold) "Resume" else "Hold")
            }
            TextButton(
                enabled = scan.ready,
                onClick = { RadioService.scanner.command(ScanCommand.SKIP) },
            ) {
                Text("Skip")
            }
            TextButton(
                enabled = scan.ready,
                onClick = { RadioService.scanner.command(ScanCommand.LOCKOUT) },
            ) {
                Text("Lockout")
            }
            TextButton(onClick = { RadioService.scanner.stop() }) { Text("Stop scan") }
        }
        TextButton(onClick = { if (scan.active) details = true else settings = true }) {
            Text(if (scan.active) "Scan details" else "Scan settings")
        }
    }
    if (scan.active || scan.status != "Scan off") {
        TextButton(onClick = { details = true }, contentPadding = PaddingValues(0.dp)) {
            Text(
                "${scan.status}${if (scan.active) " · ${scan.position}/${scan.total}" else ""}" +
                    if (scan.lockouts.isNotEmpty()) " · ${scan.lockouts.size} locked out" else "",
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
    if (settings)
        AlertDialog(
            onDismissRequest = {
                options = readFavoriteScanOptions(prefs)
                settings = false
            },
            title = { Text("Favorite scan") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Row {
                        Checkbox(
                            options.frequencyOrder,
                            { options = options.copy(frequencyOrder = it) },
                        )
                        Text("Order by frequency", Modifier.padding(top = 12.dp))
                    }
                    Row {
                        Checkbox(
                            options.includeOther,
                            { options = options.copy(includeOther = it) },
                        )
                        Text("Include data, SSTV and WFM/RDS", Modifier.padding(top = 12.dp))
                    }
                    Text("Observation: ${options.observationMs} ms")
                    Slider(
                        options.observationMs.toFloat(),
                        {
                            options =
                                options.copy(
                                    observationMs = (it / 250).toLong().coerceIn(1, 12) * 250
                                )
                        },
                        valueRange = 250f..3000f,
                        steps = 10,
                    )
                    Text("Quiet delay: ${options.resumeMs / 1000f} s")
                    Slider(
                        options.resumeMs.toFloat(),
                        {
                            options =
                                options.copy(resumeMs = (it / 500).toLong().coerceIn(0, 20) * 500)
                        },
                        valueRange = 0f..10000f,
                        steps = 19,
                    )
                    Text("Fallback threshold: ${options.thresholdDbfs} dBFS")
                    Slider(
                        options.thresholdDbfs.toFloat(),
                        { options = options.copy(thresholdDbfs = it.toInt()) },
                        valueRange = -100f..-20f,
                    )
                    Text(
                        "Saved squelch thresholds take precedence. NCO hops use up to 350 ms observation; DMR gets at least 1.2 s and other decoders 2 s. Activity is based on RF, not successful speech/packet decoding. Continuous broadcasts may hold scanning.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Text(
                        "Channels and order are captured when Scan starts. Stop/start to use subsequent channel edits.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            },
            confirmButton = {
                LiveImageLayerAnchor()
                TextButton(
                    onClick = {
                        saveFavoriteScanOptions(prefs, options)
                        settings = false
                    }
                ) {
                    Text("Save")
                }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        options = readFavoriteScanOptions(prefs)
                        settings = false
                    }
                ) {
                    Text("Cancel")
                }
            },
        )
    if (details)
        AlertDialog(
            onDismissRequest = { details = false },
            title = { Text("Scan details") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text(scan.status)
                    Text(
                        "Lockout lasts until this scan session stops. Skipped channels: ${scan.skipped.size}."
                    )
                    scan.timings.forEach { t ->
                        Text(
                            "${t.kind}: last ${t.lastMs} ms · average ${t.totalMs / t.count.coerceAtLeast(1)} ms · ${t.count} hops"
                        )
                    }
                    Text(
                        "Times include settings/key preparation and the first usable pool output; they are not USB tune-call duration alone.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    val names = favorites.associate { it.id to it.name }
                    scan.skipped.entries.take(100).forEach { (id, reason) ->
                        Text("${names[id] ?: id}: $reason")
                    }
                    if (scan.skipped.size > 100)
                        Text("${scan.skipped.size - 100} more skipped channels")
                }
            },
            confirmButton = {
                LiveImageLayerAnchor()
                TextButton(onClick = { details = false }) { Text("Close") }
            },
        )
    error?.let { message ->
        AlertDialog(
            onDismissRequest = { error = null },
            title = { Text("Scan unavailable") },
            text = { Text(message) },
            confirmButton = {
                LiveImageLayerAnchor()
                TextButton(onClick = { error = null }) { Text("OK") }
            },
        )
    }
}

internal fun readFavoriteScanOptions(prefs: android.content.SharedPreferences) =
    runCatching {
            FavoriteScanOptions(
                prefs.getBoolean("includeOther", false),
                prefs.getBoolean("frequencyOrder", false),
                prefs.getLong("observeMs", 500),
                prefs.getLong("resumeMs", 2000),
                prefs.getInt("threshold", -75),
            )
        }
        .getOrDefault(FavoriteScanOptions())

private fun saveFavoriteScanOptions(
    prefs: android.content.SharedPreferences,
    value: FavoriteScanOptions,
) {
    prefs.edit {
        putBoolean("includeOther", value.includeOther)
        putBoolean("frequencyOrder", value.frequencyOrder)
        putLong("observeMs", value.observationMs)
        putLong("resumeMs", value.resumeMs)
        putInt("threshold", value.thresholdDbfs)
    }
}
