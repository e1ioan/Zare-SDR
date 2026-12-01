package dev.carpathian.sdr.channels

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import dev.carpathian.sdr.*
import dev.carpathian.sdr.core.*
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@OptIn(ExperimentalLayoutApi::class, ExperimentalFoundationApi::class)
@Composable
internal fun ChannelsScreen(
    catalog: ChannelCatalog,
    zone: String?,
    onZone: (String?) -> Unit,
    repository: ChannelRepository,
    orderPreferences: ChannelOrderPreferences,
    fullscreen: Boolean,
    onTune: (Channel) -> Unit,
    onEdit: (Channel) -> Unit,
    onClone: (Channel) -> Unit,
    onNew: () -> Unit,
    csv: ChannelCsvActions,
) {
    var query by remember { mutableStateOf("") }
    var selected by remember { mutableStateOf<Set<String>>(emptySet()) }
    BackHandler(enabled = selected.isNotEmpty()) { selected = emptySet() }
    var targetAction by remember { mutableStateOf<String?>(null) }
    var channelMenu by remember { mutableStateOf(false) }
    var manage by remember { mutableStateOf(false) }
    var zoneName by remember { mutableStateOf("") }
    var operationError by remember { mutableStateOf<String?>(null) }
    var zoneEdit by remember { mutableStateOf<String?>(null) }
    val zoneNameView = remember { BringIntoViewRequester() }
    LaunchedEffect(zoneEdit) {
        if (zoneEdit != null) {
            withFrameNanos {}
            zoneNameView.bringIntoView()
        }
    }
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    fun action(block: suspend () -> Unit) {
        scope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (manage) operationError = e.message ?: "Could not update zones"
                else snackbar.showSnackbar(e.message ?: "Could not update channels")
            }
        }
    }
    fun deleted(block: suspend () -> ChannelRepository.Deleted) {
        action {
            val undo = block()
            selected = emptySet()
            if (
                snackbar.showSnackbar(
                    "Deleted",
                    actionLabel = "Undo",
                    duration = SnackbarDuration.Long,
                ) == SnackbarResult.ActionPerformed
            )
                repository.restore(undo)
        }
    }
    LaunchedEffect(catalog.channels, zone) {
        selected = selected.intersect(catalog.channels.map { it.id }.toSet())
    }
    val shown = orderPreferences.visible(catalog, zone, query)
    val listState = rememberLazyListState()
    var preview by remember { mutableStateOf<List<Channel>?>(null) }
    var dragging by remember { mutableStateOf<String?>(null) }
    var dragY by remember { mutableFloatStateOf(0f) }
    var committing by remember { mutableStateOf(false) }
    var focusedChannel by remember { mutableStateOf<String?>(null) }
    var channelFocusToken by remember { mutableIntStateOf(0) }
    var focusedZone by remember { mutableStateOf<String?>(null) }
    var zoneFocusToken by remember { mutableIntStateOf(0) }
    val zoneListState = rememberLazyListState()
    var zonePreview by remember { mutableStateOf<List<ChannelZone>?>(null) }
    var draggingZone by remember { mutableStateOf<String?>(null) }
    var zoneDragY by remember { mutableFloatStateOf(0f) }
    val actualZones = zonePreview ?: catalog.zones
    LaunchedEffect(actualZones.map { it.id }, focusedZone, zoneFocusToken, manage) {
        val index = actualZones.indexOfFirst { it.id == focusedZone }
        if (manage && index >= 0 && draggingZone == null) zoneListState.animateScrollToItem(index)
    }
    fun shiftZoneDrag() {
        val id = draggingZone ?: return
        val order = zonePreview ?: return
        val target =
            zoneListState.layoutInfo.visibleItemsInfo
                .minByOrNull { kotlin.math.abs((it.offset + it.size / 2) - zoneDragY) }
                ?.key as? String ?: return
        val from = order.indexOfFirst { it.id == id }
        val to = order.indexOfFirst { it.id == target }
        if (from >= 0 && to >= 0 && from != to)
            zonePreview = order.toMutableList().apply { add(to, removeAt(from)) }
    }
    LaunchedEffect(draggingZone) {
        while (draggingZone != null) {
            val info = zoneListState.layoutInfo
            val speed =
                when {
                    zoneDragY < info.viewportStartOffset + 56 -> -12f
                    zoneDragY > info.viewportEndOffset - 56 -> 12f
                    else -> 0f
                }
            if (speed != 0f) {
                zoneListState.scroll { scrollBy(speed) }
                shiftZoneDrag()
            }
            delay(32)
        }
    }
    val actual = preview ?: shown
    LaunchedEffect(actual.map { it.id }, focusedChannel, channelFocusToken) {
        val index = actual.indexOfFirst { it.id == focusedChannel }
        if (index >= 0 && dragging == null) listState.animateScrollToItem(index)
    }
    fun moveChannel(id: String, delta: Int) {
        val index = shown.indexOfFirst { it.id == id }
        val to = index + delta
        if (query.isBlank() && index >= 0 && to in shown.indices && !committing) {
            committing = true
            action {
                try {
                    val order =
                        shown.map { it.id }.toMutableList().apply { add(to, removeAt(index)) }
                    if (zone == null || zone == "favorites")
                        orderPreferences.reorder(catalog, zone, order)
                    else repository.reorder(zone, order)
                    focusedChannel = id
                    channelFocusToken++
                } finally {
                    committing = false
                }
            }
        }
    }
    fun moveZone(id: String, delta: Int) {
        val index = catalog.zones.indexOfFirst { it.id == id }
        val to = index + delta
        if (index >= 0 && to in catalog.zones.indices && !committing) {
            committing = true
            action {
                try {
                    repository.reorderZones(
                        catalog.zones
                            .map { it.id }
                            .toMutableList()
                            .apply { add(to, removeAt(index)) }
                    )
                    focusedZone = id
                    zoneFocusToken++
                } finally {
                    committing = false
                }
            }
        }
    }
    fun shiftDrag() {
        val id = dragging ?: return
        val order = preview ?: return
        val target =
            listState.layoutInfo.visibleItemsInfo
                .minByOrNull { kotlin.math.abs((it.offset + it.size / 2) - dragY) }
                ?.key as? String ?: return
        val from = order.indexOfFirst { it.id == id }
        val to = order.indexOfFirst { it.id == target }
        if (from >= 0 && to >= 0 && from != to)
            preview = order.toMutableList().apply { add(to, removeAt(from)) }
    }
    LaunchedEffect(dragging) {
        while (dragging != null) {
            val info = listState.layoutInfo
            val speed =
                when {
                    dragY < info.viewportStartOffset + 56 -> -12f
                    dragY > info.viewportEndOffset - 56 -> 12f
                    else -> 0f
                }
            if (speed != 0f) {
                listState.scroll { scrollBy(speed) }
                shiftDrag()
            }
            delay(32)
        }
    }
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(
                "Channels",
                style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = onNew, enabled = catalog.ready) { Text("+ Channel") }
            Box {
                IconButton(onClick = { channelMenu = true }, enabled = catalog.ready && !csv.busy) {
                    Text(
                        "⋮",
                        fontSize = 22.sp,
                        modifier = Modifier.semantics { contentDescription = "Channels menu" },
                    )
                }
                DropdownMenu(channelMenu, onDismissRequest = { channelMenu = false }) {
                    DropdownMenuItem(
                        text = { Text("Sort All / Favorites by frequency") },
                        onClick = {
                            channelMenu = false
                            orderPreferences.frequencyOrder()
                        },
                    )
                    DropdownMenuItem(
                        text = { Text("Manage zones") },
                        onClick = {
                            channelMenu = false
                            manage = true
                        },
                    )
                    DropdownMenuItem(
                        text = { Text("Import CSV") },
                        onClick = {
                            channelMenu = false
                            csv.import()
                        },
                    )
                    DropdownMenuItem(
                        text = { Text("Export this list") },
                        enabled = shown.isNotEmpty(),
                        onClick = {
                            channelMenu = false
                            csv.export(shown)
                        },
                    )
                    DropdownMenuItem(
                        text = { Text("Export all channels") },
                        enabled = catalog.channels.isNotEmpty(),
                        onClick = {
                            channelMenu = false
                            csv.export(catalog.visible(null))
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
                selected = zone == null,
                onClick = {
                    onZone(null)
                    selected = emptySet()
                },
                label = { Text("All") },
            )
            FilterChip(
                selected = zone == "favorites",
                onClick = {
                    onZone("favorites")
                    selected = emptySet()
                },
                label = { Text("★ Favorites") },
            )
            catalog.zones.forEach { z ->
                FilterChip(
                    selected = zone == z.id,
                    onClick = {
                        onZone(z.id)
                        selected = emptySet()
                    },
                    label = { Text(z.name, maxLines = 1) },
                )
            }
        }
        OutlinedTextField(
            query,
            onValueChange = {
                query = it.take(200)
                selected = emptySet()
            },
            label = { Text("Search name, notes or frequency") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        if (selected.isNotEmpty()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("${selected.size} selected", modifier = Modifier.weight(1f))
                TextButton(onClick = { selected = emptySet() }) { Text("Done") }
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(
                    onClick = { targetAction = "Move to zone" },
                    enabled =
                        zone != null && zone != "favorites" && catalog.zones.any { it.id != zone },
                ) {
                    Text("Move to zone")
                }
                TextButton(
                    onClick = { targetAction = "Add to zone" },
                    enabled = catalog.zones.isNotEmpty(),
                ) {
                    Text("Add to zone")
                }
                TextButton(
                    onClick = { catalog.channels.find { it.id in selected }?.let(onEdit) },
                    enabled = selected.size == 1,
                ) {
                    Text("Edit")
                }
                TextButton(
                    onClick = {
                        val ids = selected
                        deleted { repository.deleteChannels(ids) }
                    }
                ) {
                    Text("Delete")
                }
                TextButton(
                    onClick = { csv.export(catalog.visible(null).filter { it.id in selected }) },
                    enabled = !csv.busy,
                ) {
                    Text("Export")
                }
            }
        }
        if (csv.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (!catalog.ready) Text("Opening channel library…", Modifier.padding(16.dp))
        else if (shown.isEmpty())
            Text(
                if (query.isNotBlank()) "No matching channels"
                else "No channels here. Save one with ★ on Radio.",
                Modifier.padding(vertical = 20.dp),
            )
        val canDrag = query.isBlank() && selected.isEmpty() && !committing
        LazyColumn(Modifier.weight(1f), state = listState) {
            items(actual, key = { it.id }) { channel ->
                val index = actual.indexOfFirst { it.id == channel.id }
                CollectionRow(
                    title = (if (channel.favorite) "★ " else "") + channel.name,
                    subtitle =
                        "%.6f MHz · %s".format(Locale.US, channel.freqHz / 1e6, channel.mode),
                    meta =
                        catalog.zones
                            .filter { it.id in catalog.zoneIds(channel.id) }
                            .joinToString(" · ") { it.name },
                    selected = channel.id in selected || dragging == channel.id,
                    highlighted = focusedChannel == channel.id && dragging == null,
                    focusToken = channelFocusToken,
                    onClick = {
                        if (selected.isEmpty()) onTune(channel)
                        else
                            selected =
                                if (channel.id in selected) selected - channel.id
                                else selected + channel.id
                    },
                    leading = {
                        if (canDrag)
                            Box(
                                Modifier.size(44.dp)
                                    .semantics {
                                        contentDescription = "Drag to reorder ${channel.name}"
                                    }
                                    .pointerInput(zone, channel.id, shown) {
                                        detectDragGestures(
                                            onDragStart = { _ ->
                                                preview = shown
                                                dragging = channel.id
                                                focusedChannel = channel.id
                                                dragY =
                                                    listState.layoutInfo.visibleItemsInfo
                                                        .find { it.key == channel.id }
                                                        ?.let { it.offset + it.size / 2f } ?: 0f
                                            },
                                            onDragCancel = {
                                                dragging = null
                                                preview = null
                                            },
                                            onDragEnd = {
                                                val order = preview?.map { it.id }
                                                dragging = null
                                                if (order != null) {
                                                    committing = true
                                                    action {
                                                        try {
                                                            if (zone == null || zone == "favorites")
                                                                orderPreferences.reorder(
                                                                    catalog,
                                                                    zone,
                                                                    order,
                                                                )
                                                            else repository.reorder(zone, order)
                                                            channelFocusToken++
                                                        } finally {
                                                            committing = false
                                                            preview = null
                                                        }
                                                    }
                                                } else preview = null
                                            },
                                            onDrag = { change, amount ->
                                                change.consume()
                                                dragY += amount.y
                                                shiftDrag()
                                            },
                                        )
                                    },
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    "≡",
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    fontSize = 22.sp,
                                )
                            }
                    },
                ) { dismiss ->
                    DropdownMenuItem(
                        text = { Text("Tune") },
                        onClick = {
                            dismiss()
                            onTune(channel)
                        },
                    )
                    DropdownMenuItem(
                        text = { Text("Edit") },
                        onClick = {
                            dismiss()
                            onEdit(channel)
                        },
                    )
                    DropdownMenuItem(
                        text = { Text("Clone channel") },
                        onClick = {
                            dismiss()
                            onClone(channel)
                        },
                    )
                    DropdownMenuItem(
                        text = { Text("Add to zone") },
                        enabled = catalog.zones.isNotEmpty(),
                        onClick = {
                            dismiss()
                            selected = setOf(channel.id)
                            targetAction = "Add to zone"
                        },
                    )
                    DropdownMenuItem(
                        text = { Text("Move to zone") },
                        enabled =
                            zone != null &&
                                zone != "favorites" &&
                                catalog.zones.any { it.id != zone },
                        onClick = {
                            dismiss()
                            selected = setOf(channel.id)
                            targetAction = "Move to zone"
                        },
                    )
                    if (query.isBlank()) {
                        DropdownMenuItem(
                            text = { Text("Move up") },
                            enabled = index > 0 && !committing,
                            onClick = {
                                dismiss()
                                moveChannel(channel.id, -1)
                            },
                        )
                        DropdownMenuItem(
                            text = { Text("Move down") },
                            enabled = index < actual.lastIndex && !committing,
                            onClick = {
                                dismiss()
                                moveChannel(channel.id, 1)
                            },
                        )
                    }
                    DropdownMenuItem(
                        text = { Text("Export") },
                        enabled = !csv.busy,
                        onClick = {
                            dismiss()
                            csv.export(listOf(channel))
                        },
                    )
                    DropdownMenuItem(
                        text = { Text("Delete") },
                        onClick = {
                            dismiss()
                            deleted { repository.deleteChannels(setOf(channel.id)) }
                        },
                    )
                }
            }
        }
        SnackbarHost(snackbar)
    }
    if (targetAction != null)
        ReceiverPanel(targetAction!!, fullscreen, onDismiss = { targetAction = null }) {
            Text(
                if (targetAction == "Move to zone")
                    "Remove from this zone and add to the chosen zone. Other memberships stay."
                else "Keep existing memberships and add to the chosen zone.",
                fontSize = 12.sp,
            )
            catalog.zones
                .filter { targetAction != "Move to zone" || it.id != zone }
                .forEach { z ->
                    TextButton(
                        onClick = {
                            val ids = selected
                            val source = zone.takeIf { targetAction == "Move to zone" }
                            targetAction = null
                            action {
                                repository.assign(ids, z.id, source)
                                selected = emptySet()
                            }
                        }
                    ) {
                        Text(z.name)
                    }
                }
        }
    if (manage)
        ReceiverPanel(
            "Zones",
            fullscreen,
            onDismiss = {
                manage = false
                draggingZone = null
                zonePreview = null
            },
            scrollable = false,
        ) {
            operationError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            Text(
                "Zones point to channels. Deleting a zone keeps every channel in All.",
                fontSize = 12.sp,
            )
            OutlinedTextField(
                zoneName,
                onValueChange = { zoneName = it.take(80) },
                label = { Text(if (zoneEdit == null) "New zone name" else "Zone name") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().bringIntoViewRequester(zoneNameView),
            )
            FlowRow {
                Button(
                    onClick = {
                        val name = zoneName
                        val id = zoneEdit
                        action {
                            if (id == null) repository.createZone(name)
                            else repository.renameZone(id, name)
                            zoneName = ""
                            zoneEdit = null
                            operationError = null
                        }
                    },
                    enabled = zoneName.isNotBlank(),
                ) {
                    Text(if (zoneEdit == null) "Create zone" else "Save name")
                }
                if (zoneEdit != null)
                    TextButton(
                        onClick = {
                            zoneEdit = null
                            zoneName = ""
                        }
                    ) {
                        Text("Cancel")
                    }
            }
            LazyColumn(Modifier.weight(1f), state = zoneListState) {
                items(actualZones, key = { it.id }) { z ->
                    val index = actualZones.indexOfFirst { it.id == z.id }
                    CollectionRow(
                        title = z.name,
                        subtitle = "${catalog.links.count {it.zoneId==z.id}} channels",
                        selected = draggingZone == z.id,
                        highlighted = focusedZone == z.id && draggingZone == null,
                        focusToken = zoneFocusToken,
                        onClick = {
                            manage = false
                            onZone(z.id)
                            selected = emptySet()
                        },
                        leading = {
                            if (!committing)
                                Box(
                                    Modifier.size(44.dp)
                                        .semantics {
                                            contentDescription = "Drag to reorder ${z.name}"
                                        }
                                        .pointerInput(z.id, catalog.zones) {
                                            detectDragGestures(
                                                onDragStart = { _ ->
                                                    zonePreview = catalog.zones
                                                    draggingZone = z.id
                                                    focusedZone = z.id
                                                    zoneDragY =
                                                        zoneListState.layoutInfo.visibleItemsInfo
                                                            .find { it.key == z.id }
                                                            ?.let { it.offset + it.size / 2f } ?: 0f
                                                },
                                                onDragCancel = {
                                                    draggingZone = null
                                                    zonePreview = null
                                                },
                                                onDragEnd = {
                                                    val order = zonePreview?.map { it.id }
                                                    draggingZone = null
                                                    if (order != null) {
                                                        committing = true
                                                        action {
                                                            try {
                                                                repository.reorderZones(order)
                                                                zoneFocusToken++
                                                            } finally {
                                                                committing = false
                                                                zonePreview = null
                                                            }
                                                        }
                                                    } else zonePreview = null
                                                },
                                                onDrag = { change, amount ->
                                                    change.consume()
                                                    zoneDragY += amount.y
                                                    shiftZoneDrag()
                                                },
                                            )
                                        },
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(
                                        "≡",
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        fontSize = 22.sp,
                                    )
                                }
                        },
                    ) { dismiss ->
                        DropdownMenuItem(
                            text = { Text("Open zone") },
                            onClick = {
                                dismiss()
                                manage = false
                                onZone(z.id)
                            },
                        )
                        DropdownMenuItem(
                            text = { Text("Edit name") },
                            onClick = {
                                dismiss()
                                zoneEdit = z.id
                                zoneName = z.name
                            },
                        )
                        DropdownMenuItem(
                            text = { Text("Move up") },
                            enabled = index > 0 && !committing,
                            onClick = {
                                dismiss()
                                moveZone(z.id, -1)
                            },
                        )
                        DropdownMenuItem(
                            text = { Text("Move down") },
                            enabled = index < catalog.zones.lastIndex && !committing,
                            onClick = {
                                dismiss()
                                moveZone(z.id, 1)
                            },
                        )
                        DropdownMenuItem(
                            text = { Text("Delete") },
                            onClick = {
                                dismiss()
                                manage = false
                                if (zone == z.id) onZone(null)
                                deleted { repository.deleteZone(z.id) }
                            },
                        )
                    }
                }
            }
        }
}
