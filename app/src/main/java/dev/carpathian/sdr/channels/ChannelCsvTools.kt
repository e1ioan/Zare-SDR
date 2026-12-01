package dev.carpathian.sdr.channels

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.carpathian.sdr.ReceiverPanel
import dev.carpathian.sdr.core.*
import java.io.ByteArrayOutputStream
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class ChannelCsvActions(
    val busy: Boolean,
    val import: () -> Unit,
    val export: (List<Channel>) -> Unit,
)

/** Picker and bounded file work stay separate from RadioController/DSP and the database index. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun rememberChannelCsvActions(
    catalog: ChannelCatalog,
    repository: ChannelRepository,
    fullscreen: Boolean,
): ChannelCsvActions {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var pendingExport by remember { mutableStateOf<ByteArray?>(null) }
    var document by remember { mutableStateOf<ChannelCsv.Document?>(null) }
    var policy by remember { mutableStateOf(ChannelCsv.Policy.SKIP) }
    var target by remember { mutableStateOf<String?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    var importError by remember { mutableStateOf<String?>(null) }
    fun failed(e: Exception) {
        message = e.message ?: "CSV operation failed"
    }
    val exportPicker =
        rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/csv")) { uri
            ->
            val bytes = pendingExport
            pendingExport = null
            if (uri == null) busy = false
            else
                scope.launch {
                    try {
                        require(bytes != null) { "Export was interrupted. Please export again." }
                        withContext(Dispatchers.IO) {
                            (context.contentResolver.openOutputStream(uri, "wt")
                                    ?: error("Cannot open CSV destination"))
                                .use { it.write(bytes) }
                        }
                        message = "CSV exported"
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        failed(e)
                    } finally {
                        busy = false
                    }
                }
        }
    val importPicker =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri == null) busy = false
            else
                scope.launch {
                    try {
                        val parsed =
                            withContext(Dispatchers.IO) {
                                (context.contentResolver.openInputStream(uri)
                                        ?: error("Cannot open CSV"))
                                    .use { input ->
                                        val output = ByteArrayOutputStream()
                                        val buffer = ByteArray(16384)
                                        while (true) {
                                            val count = input.read(buffer)
                                            if (count < 0) break
                                            require(output.size() + count <= ChannelCsv.MAX_BYTES) {
                                                "CSV exceeds 8 MiB"
                                            }
                                            output.write(buffer, 0, count)
                                        }
                                        ChannelCsv.decode(output.toByteArray())
                                    }
                            }
                        policy = ChannelCsv.Policy.SKIP
                        target = null
                        importError = null
                        document = parsed
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        failed(e)
                    } finally {
                        busy = false
                    }
                }
        }
    document?.let { doc ->
        val plan = remember(doc, catalog, policy) { ChannelCsv.plan(doc, catalog, policy) }
        val canImport =
            catalog.ready &&
                !busy &&
                plan.operations.isNotEmpty() &&
                (policy != ChannelCsv.Policy.UPDATE || plan.ambiguous == 0) &&
                (target == null || catalog.zones.any { it.id == target })
        ReceiverPanel(
            "Import CSV preview",
            fullscreen,
            onDismiss = { if (!busy) document = null },
        ) {
            Text(
                "${doc.rows.size} valid channels · ${plan.duplicates} already exist",
                style = MaterialTheme.typography.titleMedium,
            )
            Text(
                "${doc.format} CSV · ${doc.total} records · ${doc.issues.size} rejected",
                fontSize = 12.sp,
            )
            Text(
                "Existing means the same name, frequency and mode. Nothing is saved until Import.",
                fontSize = 12.sp,
            )
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                ChannelCsv.Policy.entries.forEach { p ->
                    FilterChip(
                        selected = policy == p,
                        onClick = { policy = p },
                        enabled = !busy,
                        label = { Text(p.label) },
                    )
                }
            }
            Text(
                when (policy) {
                    ChannelCsv.Policy.SKIP ->
                        "Skip existing channels entirely; import new channels only."
                    ChannelCsv.Policy.UPDATE ->
                        "Update CSV fields and add zones; keep favorites and advanced settings."
                    ChannelCsv.Policy.KEEP_BOTH ->
                        "Create a separate channel for every valid row, including matches."
                },
                fontSize = 12.sp,
            )
            if (plan.ambiguous > 0)
                Text(
                    "${plan.ambiguous} rows match multiple existing channels. Choose Skip or Keep both.",
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.error,
                )
            Text("Optional target zone", style = MaterialTheme.typography.labelLarge)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                FilterChip(
                    selected = target == null,
                    onClick = { target = null },
                    enabled = !busy,
                    label = { Text("None") },
                )
                catalog.zones.forEach { z ->
                    FilterChip(
                        selected = target == z.id,
                        onClick = { target = z.id },
                        enabled = !busy,
                        label = { Text(z.name) },
                    )
                }
            }
            Text(
                "File zones are kept; target zone is added. Skipped channels are unchanged.",
                fontSize = 12.sp,
            )
            if (doc.format == "CHIRP")
                Text(
                    "RX only. FM → 25 kHz NFM; NFM → 12.5 kHz. TX and digital settings are ignored.",
                    fontSize = 12.sp,
                )
            importError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            Button(
                enabled = canImport,
                onClick = {
                    val expected = catalog
                    val selectedPolicy = policy
                    val selectedTarget = target
                    busy = true
                    importError = null
                    scope.launch {
                        try {
                            val result =
                                repository.importCsv(doc, selectedPolicy, selectedTarget, expected)
                            document = null
                            message =
                                "Imported ${result.added} new · ${result.updated} updated · ${result.skipped} skipped · ${doc.issues.size} rejected"
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            importError = e.message ?: "Cannot import"
                        } finally {
                            busy = false
                        }
                    }
                },
            ) {
                Text("Import · ${plan.added} new · ${plan.updated} updates")
            }
            Text(
                "CSV: name, frequency, mode, bandwidth, zones, notes. Excludes favorites, advanced settings and zone order.",
                fontSize = 12.sp,
            )
            if (doc.issues.isNotEmpty()) {
                HorizontalDivider()
                Text("Rejected records", style = MaterialTheme.typography.titleSmall)
                doc.issues.take(40).forEach { issue ->
                    Text("Record ${issue.record}: ${issue.reason}", fontSize = 12.sp)
                }
                if (doc.issues.size > 40)
                    Text(
                        "Showing first 40 of ${doc.issues.size} rejected records",
                        fontSize = 12.sp,
                    )
            }
            HorizontalDivider()
            Text("Channels preview", style = MaterialTheme.typography.titleSmall)
            doc.rows.take(50).forEach { row ->
                Text(
                    "${row.name} · ${row.freqHz} Hz · ${row.mode} · ${row.bandwidthHz} Hz",
                    fontSize = 12.sp,
                )
                if (row.zones.isNotEmpty()) Text(row.zones.joinToString(" · "), fontSize = 11.sp)
            }
            if (doc.rows.size > 50)
                Text("Showing first 50 of ${doc.rows.size} valid channels", fontSize = 12.sp)
        }
    }
    message?.let { text ->
        ReceiverPanel("CSV", fullscreen, onDismiss = { message = null }) { Text(text) }
    }
    return ChannelCsvActions(
        busy,
        import = {
            if (!busy) {
                busy = true
                try {
                    importPicker.launch(arrayOf("*/*"))
                } catch (e: Exception) {
                    busy = false
                    failed(e)
                }
            }
        },
        export = { channels ->
            if (!busy) {
                val snapshot = catalog
                val selection = channels.toList()
                busy = true
                scope.launch {
                    try {
                        require(selection.isNotEmpty()) { "No channels selected" }
                        pendingExport =
                            withContext(Dispatchers.IO) { ChannelCsv.encode(selection, snapshot) }
                        exportPicker.launch(
                            "Zare-channels-${LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))}.csv"
                        )
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        pendingExport = null
                        busy = false
                        failed(e)
                    }
                }
            }
        },
    )
}
