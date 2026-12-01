package dev.carpathian.sdr

import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.*

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DecodedLibrary(store: DecodedStore, fullscreen: Boolean, onExport: (DecodedItem) -> Unit) {
    val all by store.items.collectAsStateWithLifecycle()
    val error by store.status.collectAsStateWithLifecycle()
    var query by remember { mutableStateOf("") }
    var trash by remember { mutableStateOf(false) }
    var detail by remember { mutableStateOf<String?>(null) }
    var confirm by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val snack = remember { SnackbarHostState() }
    fun action(task: suspend () -> Unit) {
        scope.launch {
            busy = true
            try {
                task()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                snack.showSnackbar(e.message ?: "Image operation failed")
            } finally {
                busy = false
            }
        }
    }
    val shown =
        all.filter {
            it.trashed == trash &&
                (it.title + " " + it.notes + " " + it.metadata.toString()).contains(query, true)
        }
    Column(Modifier.fillMaxSize()) {
        OutlinedTextField(
            query,
            { query = it.take(200) },
            label = { Text("Search images, notes or source") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        FilterChip(
            trash,
            onClick = { trash = !trash },
            label = { Text("Image Trash (${all.count {it.trashed}})") },
        )
        if (error.isNotBlank()) Text(error, fontSize = 11.sp)
        if (shown.isEmpty())
            Text(
                "No matching images. SSTV and Balloon images appear here.",
                Modifier.padding(vertical = 12.dp),
            )
        LazyColumn(Modifier.weight(1f)) {
            items(shown, key = { it.id }) { item ->
                CollectionRow(
                    title = item.title,
                    subtitle =
                        "${item.metadata.optString("mode")} · ${item.metadata.optString("disposition")}",
                    meta =
                        if (item.metadata.optString("decoder") == "BALLOON")
                            "${item.metadata.optInt("uniquePackets")} packets · ${item.metadata.optString("transport")}"
                        else
                            "${if(item.metadata.optString("imageKind")=="RECOVERY_SCOPE") "Recovery scope" else "${item.metadata.optInt("validRows")} rows"} · ${item.metadata.optString("origin")}",
                    onClick = { detail = item.id },
                ) { dismiss ->
                    DropdownMenuItem(
                        text = { Text("View / edit") },
                        onClick = {
                            dismiss()
                            detail = item.id
                        },
                    )
                    if (!item.trashed) {
                        DropdownMenuItem(
                            text = { Text("Export image") },
                            enabled = !busy,
                            onClick = {
                                dismiss()
                                onExport(item)
                            },
                        )
                        DropdownMenuItem(
                            text = { Text("Delete") },
                            enabled = !busy,
                            onClick = {
                                dismiss()
                                action {
                                    store.trash(item.id, true)
                                    busy = false
                                    if (
                                        snack.showSnackbar(
                                            "Image moved to Trash",
                                            "Undo",
                                            duration = SnackbarDuration.Long,
                                        ) == SnackbarResult.ActionPerformed
                                    )
                                        store.trash(item.id, false)
                                }
                            },
                        )
                    } else {
                        DropdownMenuItem(
                            text = { Text("Restore") },
                            enabled = !busy,
                            onClick = {
                                dismiss()
                                action { store.trash(item.id, false) }
                            },
                        )
                        DropdownMenuItem(
                            text = { Text("Delete permanently") },
                            enabled = !busy,
                            onClick = {
                                dismiss()
                                detail = item.id
                                confirm = true
                            },
                        )
                    }
                }
            }
        }
        SnackbarHost(snack)
    }
    all.find { it.id == detail }
        ?.let { item ->
            key(item.id) {
                var title by remember { mutableStateOf(item.title) }
                var notes by remember { mutableStateOf(item.notes) }
                var retry by remember { mutableIntStateOf(0) }
                val image by
                    produceState<DecodedImageLoad>(DecodedImageLoad.Loading, item.id, retry) {
                        value = DecodedImageLoad.Loading
                        value =
                            withContext(Dispatchers.IO) {
                                DecodedImageReader.read { store.imageFile(item.id) }
                            }
                    }
                // Keep immutable bitmap references alive for Compose/render ownership.
                // An effect capturing delegated state can otherwise recycle the NEW bitmap
                // while disposing the previous (initially null) state.
                ReceiverPanel(
                    "Decoded image",
                    fullscreen,
                    onDismiss = { if (!busy) detail = null },
                ) {
                    when (val result = image) {
                        DecodedImageLoad.Loading -> LinearProgressIndicator(Modifier.fillMaxWidth())
                        is DecodedImageLoad.Ready ->
                            Image(
                                result.bitmap.asImageBitmap(),
                                item.title,
                                Modifier.fillMaxWidth().heightIn(max = 300.dp).clickable(
                                    enabled = !busy,
                                    onClickLabel = "Open original image in viewer",
                                    role = Role.Button,
                                ) {
                                    action {
                                        DecodedImageViewer.open(context) {
                                            store.imageFile(item.id)
                                        }
                                    }
                                },
                            )
                        is DecodedImageLoad.Failed -> {
                            Text(result.message, color = MaterialTheme.colorScheme.error)
                            TextButton(onClick = { retry++ }) { Text("Retry image") }
                        }
                    }
                    OutlinedTextField(
                        title,
                        { title = it.take(200) },
                        label = { Text("Title") },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        notes,
                        { notes = it.take(2000) },
                        label = { Text("Notes") },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    val m = item.metadata
                    if (m.optString("decoder") == "BALLOON") {
                        Text(
                            "${m.optString("transport")} · ${m.optString("disposition")} · ${m.optInt("width")} × ${m.optInt("height")}"
                        )
                        Text(
                            "${m.optLong("uniquePackets")} packets · total ${if(m.isNull("totalPackets")) "unknown" else m.optLong("totalPackets")} · observed gaps ${m.optLong("observedGaps")}"
                        )
                        Text(
                            "${m.optLong("frequencyHz") / 1e6} MHz · source ${m.optString("sourceId")} · samples ${m.optLong("sourceFirstSample")}–${m.optLong("sourceLastSample")}"
                        )
                    } else {
                        Text(
                            "${m.optString("mode")} · ${m.optString("disposition")} · ${if(m.optString("imageKind")=="RECOVERY_SCOPE") "recovery scope · alignment unknown" else "${m.optInt("validRows")}/${m.optInt("height")} decoded rows"}",
                            fontSize = 12.sp,
                        )
                        Text(
                            "Source ${m.optString("origin")} · ${m.optInt("sourceRate")} Hz; decoder ticks ${m.optLong("firstTick")}–${m.optLong("lastTick")} at ${m.optInt("clockRate")} Hz",
                            fontSize = 11.sp,
                        )
                    }
                    m.optString("reason")
                        .takeIf { it.isNotBlank() }
                        ?.let { Text(it, fontSize = 11.sp) }
                    FlowRow {
                        Button(
                            onClick = {
                                action {
                                    store.edit(item.id, title, notes)
                                    detail = null
                                }
                            },
                            enabled = !busy && title.isNotBlank(),
                        ) {
                            Text("Save")
                        }
                        if (!item.trashed) {
                            TextButton(onClick = { onExport(item) }, enabled = !busy) {
                                Text("Export image")
                            }
                            TextButton(
                                onClick = {
                                    action {
                                        store.trash(item.id, true)
                                        detail = null
                                        busy = false
                                        if (
                                            snack.showSnackbar(
                                                "Image moved to Trash",
                                                "Undo",
                                                duration = SnackbarDuration.Long,
                                            ) == SnackbarResult.ActionPerformed
                                        )
                                            store.trash(item.id, false)
                                    }
                                },
                                enabled = !busy,
                            ) {
                                Text("Delete")
                            }
                        } else {
                            TextButton(
                                onClick = {
                                    action {
                                        store.trash(item.id, false)
                                        detail = null
                                    }
                                },
                                enabled = !busy,
                            ) {
                                Text("Restore")
                            }
                            TextButton(onClick = { confirm = true }, enabled = !busy) {
                                Text("Delete permanently")
                            }
                        }
                    }
                }
                if (confirm)
                    ReceiverPanel(
                        "Delete image permanently?",
                        fullscreen,
                        onDismiss = { confirm = false },
                    ) {
                        Text("This deletes the image and metadata. It cannot be undone.")
                        Button(
                            onClick = {
                                action {
                                    store.purge(item.id)
                                    detail = null
                                    confirm = false
                                }
                            },
                            enabled = !busy,
                        ) {
                            Text("Delete permanently")
                        }
                    }
            }
        }
}
