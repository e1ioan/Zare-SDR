package dev.carpathian.sdr.library

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.carpathian.sdr.*
import dev.carpathian.sdr.core.*
import dev.carpathian.sdr.textpaint.PaintSheet
import java.time.*
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private fun date(item: LibraryItem): String =
    DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
        .format(Instant.ofEpochMilli(item.startedAt).atZone(ZoneId.systemDefault()))

private fun frequency(item: LibraryItem) =
    if (item.freqHz > 0) "%.6f MHz".format(Locale.US, item.freqHz / 1e6) else "Frequency unknown"

@OptIn(ExperimentalLayoutApi::class, ExperimentalFoundationApi::class)
@Composable
internal fun LibraryScreen(
    repository: LibraryRepository,
    catalog: ChannelCatalog,
    state: RadioState,
    wav: WavPlaybackState,
    busy: Boolean,
    fullscreen: Boolean,
    actionStatus: String,
    onTools: () -> Unit,
    onImportWav: () -> Unit,
    onImportIq: () -> Unit,
    onPlay: (LibraryItem, String?, Boolean) -> Unit,
    onOpenWavSstv: () -> Unit,
    onExport: (LibraryItem) -> Unit,
    onToggle: () -> Unit,
    onStop: () -> Unit,
    onSeek: (Long) -> Unit,
    decoded: DecodedStore,
    onExportImage: (DecodedItem) -> Unit,
) {
    var paintSheet by rememberSaveable { mutableStateOf(false) }
    var inspectId by rememberSaveable { mutableStateOf<String?>(null) }
    if (paintSheet)
        PaintSheet(
            repository,
            state.config.frequencyHz + state.channelOffsetHz,
            { paintSheet = false },
            { id ->
                paintSheet = false
                inspectId = id
            },
        )
    inspectId?.let { FileSpectrogramDialog(repository, it) { inspectId = null } }
    var ssdvImport by rememberSaveable { mutableStateOf(false) }
    if (ssdvImport) dev.carpathian.sdr.SsdvImportDialog { ssdvImport = false }
    val entries by repository.entries.collectAsStateWithLifecycle(emptyList())
    val index by repository.status.collectAsStateWithLifecycle()
    val channelNames =
        remember(catalog.channels) { catalog.channels.associate { it.id to it.name } }
    val items =
        remember(entries, channelNames) {
            entries.map { it.model(channelNames[it.channelId].orEmpty()) }
        }
    var images by remember { mutableStateOf(false) }
    val requestedImages by
        dev.carpathian.sdr.LiveImagePopupOwner.libraryImages.collectAsStateWithLifecycle()
    LaunchedEffect(requestedImages) {
        if (requestedImages) {
            images = true
            dev.carpathian.sdr.LiveImagePopupOwner.libraryImages.value = false
        }
    }
    var query by remember { mutableStateOf("") }
    var filter by remember { mutableStateOf(LibraryFilter()) }
    var filters by remember { mutableStateOf(false) }
    var menu by remember { mutableStateOf(false) }
    var detail by remember { mutableStateOf<String?>(null) }
    BackHandler(enabled = images) { images = false }
    var permanent by remember { mutableStateOf<List<String>?>(null) }
    var working by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    fun action(block: suspend () -> Unit) {
        scope.launch {
            working = true
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                snackbar.showSnackbar(e.message ?: "Library operation failed")
            } finally {
                working = false
            }
        }
    }
    fun delete(ids: List<String>) {
        scope.launch {
            try {
                working = true
                repository.trash(ids)
                detail = null
                working = false
                if (
                    snackbar.showSnackbar(
                        "Moved to Trash",
                        actionLabel = "Undo",
                        duration = SnackbarDuration.Long,
                    ) == SnackbarResult.ActionPerformed
                )
                    repository.restore(ids)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                snackbar.showSnackbar(e.message ?: "Cannot delete recording")
            } finally {
                working = false
            }
        }
    }
    val shown = remember(items, filter, query) { filter.apply(items, query) }
    val canPlay =
        !state.tuningLocked &&
            !state.running &&
            !state.audioFinalizing &&
            !state.capturing &&
            !wav.active &&
            !busy &&
            !working
    val trashCount = items.count { it.deletedAt != null }
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(
                "Library",
                style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = onTools) { Text("+ Record") }
            Box {
                IconButton(onClick = { menu = true }, enabled = !busy && !working) {
                    Text(
                        "⋮",
                        fontSize = 22.sp,
                        modifier = Modifier.semantics { contentDescription = "Library menu" },
                    )
                }
                DropdownMenu(menu, onDismissRequest = { menu = false }) {
                    DropdownMenuItem(
                        text = { Text("Create spectrogram text") },
                        onClick = {
                            menu = false
                            paintSheet = true
                        },
                    )
                    DropdownMenuItem(
                        text = { Text("Import WAV") },
                        onClick = {
                            menu = false
                            onImportWav()
                        },
                    )
                    DropdownMenuItem(
                        text = { Text("Import SSDV packets") },
                        onClick = {
                            menu = false
                            ssdvImport = true
                        },
                    )
                    DropdownMenuItem(
                        text = { Text("Import IQ") },
                        onClick = {
                            menu = false
                            onImportIq()
                        },
                    )
                    DropdownMenuItem(
                        text = { Text("Refresh") },
                        onClick = {
                            menu = false
                            action { repository.refresh() }
                        },
                    )
                    DropdownMenuItem(
                        text = { Text("Empty Trash ($trashCount)") },
                        enabled = trashCount > 0,
                        onClick = {
                            menu = false
                            permanent = items.filter { it.deletedAt != null }.map { it.id }
                        },
                    )
                }
            }
        }
        Row(
            Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            FilterChip(
                selected = !images && filter.kind == null && !filter.trash,
                onClick = {
                    images = false
                    filter = filter.copy(kind = null, trash = false)
                },
                label = { Text("Recordings") },
            )
            FilterChip(
                selected = !images && filter.kind == AssetKind.AUDIO && !filter.trash,
                onClick = {
                    images = false
                    filter = filter.copy(kind = AssetKind.AUDIO, trash = false)
                },
                label = { Text("Audio") },
            )
            FilterChip(
                selected = !images && filter.kind == AssetKind.IQ && !filter.trash,
                onClick = {
                    images = false
                    filter = filter.copy(kind = AssetKind.IQ, trash = false)
                },
                label = { Text("IQ") },
            )
            FilterChip(
                selected = !images && filter.trash,
                onClick = {
                    images = false
                    filter = filter.copy(kind = null, trash = true)
                },
                label = { Text("Trash ($trashCount)") },
            )
            FilterChip(selected = images, onClick = { images = true }, label = { Text("Images") })
            TextButton(onClick = { filters = true }) { Text("Filters ▾") }
        }
        if (images) {
            DecodedLibrary(decoded, fullscreen, onExportImage)
            return@Column
        }
        OutlinedTextField(
            query,
            onValueChange = { query = it.take(200) },
            label = { Text("Search title, notes, date or frequency") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        val filtered =
            filter.fromDate != null ||
                filter.toDate != null ||
                filter.fromHz != null ||
                filter.toHz != null ||
                filter.channelId != null
        if (filtered)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "${shown.size} matching · filters applied",
                    fontSize = 11.sp,
                    modifier = Modifier.weight(1f),
                )
                TextButton(
                    onClick = { filter = LibraryFilter(kind = filter.kind, trash = filter.trash) }
                ) {
                    Text("Clear filters")
                }
            }
        if (filter.trash)
            Text(
                "Trash keeps files and uses storage until permanently deleted.",
                fontSize = 11.sp,
                modifier = Modifier.padding(vertical = 4.dp),
            )
        if (actionStatus.isNotBlank())
            Text(actionStatus, fontSize = 11.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
        if (index.error.isNotBlank())
            Text(index.error, fontSize = 12.sp, color = MaterialTheme.colorScheme.error)
        if (index.busy || working || busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (wav.active) {
            WavPlaybackControls(wav, onToggle, onStop, onSeek)
            TextButton(onClick = onOpenWavSstv) { Text("SSTV · Auto") }
        }
        if (shown.isEmpty())
            Text(
                if (!index.ready) "Indexing recordings…"
                else if (items.isEmpty()) "No recordings yet. Use + Record or import a file."
                else "No matching recordings",
                Modifier.padding(vertical = 18.dp),
            )
        LazyColumn(Modifier.weight(1f)) {
            items(shown, key = { it.id }) { item ->
                CollectionRow(
                    title = item.title,
                    subtitle =
                        "${frequency(item)}${if(item.mode.isNotBlank()) " · ${item.mode}" else ""}",
                    meta =
                        "${if(item.kind==AssetKind.AUDIO) "WAV" else "IQ"} · ${audioTime((item.durationS*1000).toLong())} · ${date(item)}${if(item.error.isNotBlank()) " · ${item.error}" else ""}",
                    onClick = { detail = item.id },
                ) { dismiss ->
                    DropdownMenuItem(
                        text = { Text("Edit / details") },
                        onClick = {
                            dismiss()
                            detail = item.id
                        },
                    )
                    if (item.deletedAt == null) {
                        DropdownMenuItem(
                            text = { Text("View spectrogram") },
                            enabled = item.error.isBlank(),
                            onClick = {
                                dismiss()
                                inspectId = item.id
                            },
                        )
                        DropdownMenuItem(
                            text = { Text("Export") },
                            enabled = !working && !busy,
                            onClick = {
                                dismiss()
                                onExport(item)
                            },
                        )
                        DropdownMenuItem(
                            text = { Text("Delete") },
                            enabled = !working,
                            onClick = {
                                dismiss()
                                delete(listOf(item.id))
                            },
                        )
                        if (item.kind == AssetKind.IQ) {
                            DropdownMenuItem(
                                text = { Text("Identify signal") },
                                enabled = canPlay && item.error.isBlank(),
                                onClick = {
                                    dismiss()
                                    detail = null
                                    onPlay(item, null, true)
                                },
                            )
                        }
                        RecordingDecodeSubmenu(
                            repository = repository,
                            item = item,
                            enabled = canPlay && item.error.isBlank(),
                            onSelect = { decoder ->
                                dismiss()
                                detail = null
                                onPlay(item, decoder, false)
                            },
                        )
                    } else {
                        DropdownMenuItem(
                            text = { Text("Restore") },
                            enabled = !working,
                            onClick = {
                                dismiss()
                                action { repository.restore(item.id) }
                            },
                        )
                        DropdownMenuItem(
                            text = { Text("Delete permanently") },
                            enabled = !working,
                            onClick = {
                                dismiss()
                                permanent = listOf(item.id)
                            },
                        )
                    }
                }
            }
        }
        SnackbarHost(snackbar)
    }
    if (filters)
        LibraryFilters(
            filter,
            catalog,
            fullscreen,
            onDismiss = { filters = false },
            onApply = {
                filter = it
                filters = false
            },
        )
    val current = items.find { it.id == detail }
    if (current != null)
        key(current.id) {
            var title by remember { mutableStateOf(current.title) }
            var notes by remember { mutableStateOf(current.notes) }
            var channel by remember { mutableStateOf(current.channelId) }
            var editError by remember { mutableStateOf<String?>(null) }
            ReceiverPanel("Recording", fullscreen, onDismiss = { if (!working) detail = null }) {
                OutlinedTextField(
                    title,
                    onValueChange = { title = it.take(120) },
                    label = { Text("Title") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Text("${frequency(current)} · ${current.mode.ifBlank {"Mode unknown"}}")
                Text(
                    "${date(current)} · ${if(current.source in listOf("IMPORT","UNKNOWN") && current.kind==AssetKind.AUDIO) "added time; capture time unknown" else "capture time"}",
                    fontSize = 12.sp,
                )
                Text(
                    "${current.kind} · ${current.sampleRate} Hz${if(current.audioChannels>0) " · ${current.audioChannels} ch" else ""} · ${audioTime((current.durationS*1000).toLong())} · %.2f MB"
                        .format(Locale.US, current.sizeBytes / 1e6),
                    fontSize = 12.sp,
                )
                Text(
                    "Source: ${current.source} · ${current.path.substringAfterLast('/')}",
                    fontSize = 11.sp,
                )
                if (current.kind == AssetKind.IQ)
                    Text(
                        "Frequency = capture center. IQ restores saved receiver settings; ASDRIQ01 uses the current mode.",
                        fontSize = 12.sp,
                    )
                current.error
                    .takeIf { it.isNotBlank() }
                    ?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                OutlinedTextField(
                    notes,
                    onValueChange = { notes = it.take(2000) },
                    label = { Text("Notes") },
                    minLines = 2,
                    maxLines = 5,
                    modifier = Modifier.fillMaxWidth(),
                )
                Text("Related channel", style = MaterialTheme.typography.labelLarge)
                ChannelChoice(catalog, channel, "None", onChange = { channel = it })
                Text("Edits change labels and associations only.", fontSize = 11.sp)
                editError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Button(
                        onClick = {
                            action {
                                try {
                                    repository.edit(current.id, title, notes, channel)
                                    detail = null
                                } catch (e: Exception) {
                                    editError = e.message
                                    throw e
                                }
                            }
                        },
                        enabled = title.isNotBlank() && !working,
                    ) {
                        Text("Save")
                    }
                    if (current.deletedAt == null) {
                        OutlinedButton(
                            onClick = { onPlay(current, null, false) },
                            enabled = canPlay && current.error.isBlank(),
                        ) {
                            Text(if (current.kind == AssetKind.AUDIO) "Play WAV" else "Replay IQ")
                        }
                        if (current.kind == AssetKind.IQ) {
                            OutlinedButton(
                                onClick = {
                                    detail = null
                                    onPlay(current, null, true)
                                },
                                enabled = canPlay && current.error.isBlank(),
                            ) {
                                Text("Identify signal")
                            }
                        }
                        RecordingDecoderChooser(
                            current,
                            repository,
                            canPlay && current.error.isBlank(),
                        ) { decoder ->
                            detail = null
                            onPlay(current, decoder, false)
                        }
                    } else {
                        TextButton(
                            onClick = {
                                action {
                                    repository.restore(current.id)
                                    detail = null
                                }
                            },
                            enabled = !working,
                        ) {
                            Text("Restore")
                        }
                        TextButton(
                            onClick = { permanent = listOf(current.id) },
                            enabled = !working,
                        ) {
                            Text("Delete permanently")
                        }
                    }
                }
                if (!canPlay && current.deletedAt == null)
                    Text(
                        "Stop receiver/playback and finish captures before file playback.",
                        fontSize = 11.sp,
                    )
            }
        }
    permanent?.let { ids ->
        ReceiverPanel(
            "Delete permanently?",
            fullscreen,
            onDismiss = { if (!working) permanent = null },
        ) {
            Text(
                "Permanently remove ${ids.size} recording files from this phone? This cannot be undone."
            )
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = {
                        action {
                            repository.purge(ids)
                            permanent = null
                            detail = null
                        }
                    },
                    enabled = !working && !busy,
                ) {
                    Text("Delete permanently")
                }
                TextButton(onClick = { permanent = null }, enabled = !working) { Text("Cancel") }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LibraryFilters(
    value: LibraryFilter,
    catalog: ChannelCatalog,
    fullscreen: Boolean,
    onDismiss: () -> Unit,
    onApply: (LibraryFilter) -> Unit,
) {
    var from by remember { mutableStateOf(value.fromDate?.toString().orEmpty()) }
    var to by remember { mutableStateOf(value.toDate?.toString().orEmpty()) }
    var low by remember {
        mutableStateOf(value.fromHz?.let { "%.6f".format(Locale.US, it / 1e6) }.orEmpty())
    }
    var high by remember {
        mutableStateOf(value.toHz?.let { "%.6f".format(Locale.US, it / 1e6) }.orEmpty())
    }
    var channel by remember { mutableStateOf(value.channelId) }
    var sort by remember { mutableStateOf(value.sort) }
    var error by remember { mutableStateOf<String?>(null) }
    ReceiverPanel("Library filters", fullscreen, onDismiss) {
        Text(
            "Local time; imported WAVs show added time when capture time is unknown.",
            fontSize = 12.sp,
        )
        FlowRow {
            TextButton(
                onClick = {
                    from = ""
                    to = ""
                }
            ) {
                Text("All dates")
            }
            TextButton(
                onClick = {
                    from = LocalDate.now().toString()
                    to = from
                }
            ) {
                Text("Today")
            }
            TextButton(
                onClick = {
                    from = LocalDate.now().minusDays(6).toString()
                    to = LocalDate.now().toString()
                }
            ) {
                Text("Last 7 days")
            }
        }
        OutlinedTextField(
            from,
            onValueChange = { from = it },
            label = { Text("From date · YYYY-MM-DD") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            to,
            onValueChange = { to = it },
            label = { Text("Through date · YYYY-MM-DD") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            low,
            onValueChange = { low = it },
            label = { Text("From frequency · MHz") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            high,
            onValueChange = { high = it },
            label = { Text("Through frequency · MHz") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Text("Channel", style = MaterialTheme.typography.labelLarge)
        ChannelChoice(catalog, channel, "Any", onChange = { channel = it })
        Text("Sort", style = MaterialTheme.typography.labelLarge)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            LibrarySort.entries.forEach { s ->
                FilterChip(selected = sort == s, onClick = { sort = s }, label = { Text(s.label) })
            }
        }
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        Button(
            onClick = {
                try {
                    onApply(
                        value.copy(
                            fromDate = from.takeIf { it.isNotBlank() }?.let(LocalDate::parse),
                            toDate = to.takeIf { it.isNotBlank() }?.let(LocalDate::parse),
                            fromHz = low.takeIf { it.isNotBlank() }?.let(FrequencyInput::parseMhz),
                            toHz = high.takeIf { it.isNotBlank() }?.let(FrequencyInput::parseMhz),
                            channelId = channel,
                            satelliteId = null,
                            sort = sort,
                        )
                    )
                } catch (e: Exception) {
                    error = "Check dates and frequency limits; each From must precede Through."
                }
            }
        ) {
            Text("Apply filters")
        }
    }
}

@Composable
private fun ChannelChoice(
    catalog: ChannelCatalog,
    value: String?,
    emptyLabel: String,
    onChange: (String?) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    var search by remember { mutableStateOf("") }
    val matches =
        remember(catalog.channels, search) {
            catalog.channels.filter { it.matches(search) }.sortedBy { it.freqHz }
        }
    Box {
        OutlinedButton(
            onClick = {
                search = ""
                open = true
            }
        ) {
            Text(
                (catalog.channels.find { it.id == value }?.name ?: emptyLabel) + " ▾",
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        DropdownMenu(
            open,
            onDismissRequest = { open = false },
            modifier = Modifier.widthIn(min = 240.dp, max = 360.dp).heightIn(max = 400.dp),
        ) {
            OutlinedTextField(
                search,
                onValueChange = { search = it.take(120) },
                label = { Text("Search channels") },
                singleLine = true,
                modifier = Modifier.padding(horizontal = 12.dp),
            )
            DropdownMenuItem(
                text = { Text(emptyLabel) },
                onClick = {
                    onChange(null)
                    open = false
                },
            )
            matches.take(60).forEach { c ->
                DropdownMenuItem(
                    text = {
                        Column {
                            Text(c.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text("%.6f MHz".format(Locale.US, c.freqHz / 1e6), fontSize = 11.sp)
                        }
                    },
                    onClick = {
                        onChange(c.id)
                        open = false
                    },
                )
            }
            if (matches.size > 60)
                Text(
                    "${matches.size} matches; narrow your search",
                    fontSize = 11.sp,
                    modifier = Modifier.padding(12.dp),
                )
        }
    }
}
