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

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
internal fun ChannelEditor(
    channel: Channel,
    zones: Set<String>,
    catalog: ChannelCatalog,
    fullscreen: Boolean,
    currentZoom: Float,
    onDismiss: () -> Unit,
    onSave: suspend (Channel, Set<String>, List<String>) -> Unit,
    isClone: Boolean = false,
) {
    var name by remember {
        mutableStateOf(
            if (!isClone && catalog.channels.none { it.id == channel.id }) "" else channel.name
        )
    }
    var frequency by remember { mutableStateOf("%.6f".format(Locale.US, channel.freqHz / 1e6)) }
    var mode by remember { mutableStateOf(channel.mode) }
    var decoder by remember { mutableStateOf(channel.decoder) }
    var decoderMenu by remember { mutableStateOf(false) }
    var keyRef by remember { mutableStateOf(channel.dmrKeyRef) }
    var bandwidth by remember { mutableIntStateOf(channel.bandwidthHz) }
    var notes by remember { mutableStateOf(channel.notes) }
    var favorite by remember { mutableStateOf(channel.favorite) }
    var membership by remember { mutableStateOf(zones) }
    var newZoneName by remember { mutableStateOf("") }
    var newZones by remember { mutableStateOf<List<String>>(emptyList()) }
    var zoneError by remember { mutableStateOf<String?>(null) }
    var zoomEdited by remember { mutableStateOf(false) }
    var savedZoom by remember {
        mutableFloatStateOf(
            channel.zoom
                ?: channel.legacySnapshot?.let {
                    runCatching { StationPresets.decode(it).single().zoom }.getOrNull()
                }
                ?: currentZoom
        )
    }
    var advanced by remember { mutableStateOf(false) }
    var sql by remember {
        mutableStateOf(channel.squelchDbfs?.let { if (it == -120) "off" else it.toString() } ?: "")
    }
    var gain by remember {
        mutableStateOf(channel.gainIndex?.let { if (it == -1) "auto" else it.toString() } ?: "")
    }
    var rate by remember { mutableStateOf(channel.sampleRate) }
    var agc by remember { mutableStateOf(channel.agc) }
    var error by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    ModalBottomSheet(
        onDismissRequest = { if (!saving) onDismiss() },
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        LiveImageLayerAnchor()
        val window = (LocalView.current.parent as? DialogWindowProvider)?.window
        DisposableEffect(window, fullscreen) {
            window?.let { w ->
                WindowCompat.getInsetsController(w, w.decorView).apply {
                    hide(WindowInsetsCompat.Type.statusBars())
                    if (fullscreen) hide(WindowInsetsCompat.Type.navigationBars())
                    systemBarsBehavior =
                        WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                }
            }
            onDispose {}
        }
        Column(
            Modifier.fillMaxWidth().imePadding().padding(horizontal = 20.dp).heightIn(max = 760.dp)
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    if (isClone) "Clone channel" else "Channel",
                    style = MaterialTheme.typography.titleLarge,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = onDismiss, enabled = !saving) { Text("Cancel") }
                Button(
                    enabled = !saving && name.isNotBlank(),
                    onClick = {
                        try {
                            val value =
                                channel.copy(
                                    name = name.trim(),
                                    freqHz =
                                        FrequencyInput.parseMhz(
                                            frequency,
                                            FrequencyInput.RADIO_RANGE_HZ,
                                        ),
                                    mode = mode,
                                    bandwidthHz = bandwidth,
                                    notes = notes,
                                    favorite = favorite,
                                    zoom = if (isClone && !zoomEdited) channel.zoom else savedZoom,
                                    decoder = decoder,
                                    dmrKeyRef =
                                        if (decoder == "DMR" || decoder == "M17") keyRef else null,
                                    squelchDbfs =
                                        if (sql.isBlank()) null
                                        else if (sql.trim().equals("off", true)) -120
                                        else sql.trim().toInt(),
                                    gainIndex =
                                        if (gain.isBlank()) null
                                        else if (gain.trim().equals("auto", true)) -1
                                        else gain.trim().toInt(),
                                    sampleRate = rate,
                                    agc = agc,
                                )
                            saving = true
                            error = null
                            scope.launch {
                                try {
                                    onSave(
                                        value,
                                        membership,
                                        newZones +
                                            listOfNotNull(newZoneName.takeIf { it.isNotBlank() }),
                                    )
                                    onDismiss()
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    error = e.message ?: "Cannot save"
                                } finally {
                                    saving = false
                                }
                            }
                        } catch (e: Exception) {
                            error = e.message ?: "Check the fields"
                        }
                    },
                ) {
                    Text(if (saving) "Saving…" else "Save")
                }
            }
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            Column(
                Modifier.weight(1f, fill = false)
                    .verticalScroll(rememberScrollState())
                    .padding(bottom = 20.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    name,
                    onValueChange = { name = it.take(80) },
                    label = { Text("Name") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    frequency,
                    onValueChange = { frequency = it },
                    label = { Text("Frequency · MHz") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    modifier = Modifier.fillMaxWidth(),
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    DemodMode.entries.forEach { m ->
                        FilterChip(
                            selected = mode == m,
                            onClick = {
                                mode = m
                                bandwidth = Channel.widths(m).first()
                            },
                            label = { Text(m.name) },
                        )
                    }
                }
                Box {
                    OutlinedButton(
                        onClick = { decoderMenu = true },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("Decoder · " + (decoder?.let(::decoderLabel) ?: "None"))
                    }
                    DropdownMenu(
                        expanded = decoderMenu,
                        onDismissRequest = { decoderMenu = false },
                    ) {
                        DropdownMenuItem(
                            text = { Text("None") },
                            onClick = {
                                keyRef = null
                                decoder = null
                                decoderMenu = false
                            },
                        )
                        DecoderMenuItems(
                            active = decoder,
                            summaryLabel = "Selected decoder",
                            onSelect = { id ->
                                if (id != decoder) keyRef = null
                                decoder = id
                                decoderMenu = false
                            },
                        )
                    }
                }
                if (decoder == "DMR" || decoder == "M17")
                    ChannelDmrKeyControl(fullscreen, keyRef, decoder == "M17") { keyRef = it }
                Text("Bandwidth", style = MaterialTheme.typography.labelLarge)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    Channel.widths(mode).forEach { width ->
                        FilterChip(
                            selected = bandwidth == width,
                            onClick = { bandwidth = width },
                            label = { Text("${width/1000.0} kHz") },
                        )
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(favorite, onCheckedChange = { favorite = it })
                    Text("★ Favorites")
                }
                Text("Zones", style = MaterialTheme.typography.labelLarge)
                if (catalog.zones.isEmpty() && newZones.isEmpty())
                    Text(
                        "Pick or create zones. Channels without one stay in All.",
                        fontSize = 12.sp,
                    )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    catalog.zones.forEach { z ->
                        FilterChip(
                            selected = z.id in membership,
                            onClick = {
                                membership =
                                    if (z.id in membership) membership - z.id else membership + z.id
                            },
                            label = { Text(z.name) },
                        )
                    }
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    newZones.forEach { name ->
                        InputChip(
                            selected = true,
                            onClick = { newZones = newZones - name },
                            label = { Text("$name ×") },
                        )
                    }
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedTextField(
                        newZoneName,
                        onValueChange = {
                            newZoneName = it.take(80)
                            zoneError = null
                        },
                        label = { Text("New zone") },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(
                        onClick = {
                            try {
                                val value = validZoneName(newZoneName)
                                val existing =
                                    catalog.zones.find { zoneKey(it.name) == zoneKey(value) }
                                if (existing != null) membership = membership + existing.id
                                else if (newZones.none { zoneKey(it) == zoneKey(value) })
                                    newZones = newZones + value
                                newZoneName = ""
                                zoneError = null
                            } catch (e: Exception) {
                                zoneError = e.message
                            }
                        },
                        enabled = newZoneName.isNotBlank() && !saving,
                    ) {
                        Text("Add")
                    }
                }
                zoneError?.let {
                    Text(it, color = MaterialTheme.colorScheme.error, fontSize = 12.sp)
                }
                Text("New zones are created when you save this channel.", fontSize = 11.sp)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "Spectrum zoom · %.2f×".format(Locale.US, savedZoom),
                        Modifier.weight(1f),
                        fontSize = 12.sp,
                    )
                    TextButton(
                        onClick = {
                            savedZoom = currentZoom
                            zoomEdited = true
                        }
                    ) {
                        Text("Use current")
                    }
                }
                ReceiverSlider(
                    savedZoom,
                    {
                        savedZoom = it
                        zoomEdited = true
                    },
                    Modifier.fillMaxWidth(),
                    range = 1f..16f,
                    label = "Saved channel spectrum zoom",
                )
                OutlinedTextField(
                    notes,
                    onValueChange = { notes = it.take(2000) },
                    label = { Text("Notes") },
                    modifier = Modifier.fillMaxWidth(),
                    minLines = 2,
                    maxLines = 5,
                )
                TextButton(onClick = { advanced = !advanced }) {
                    Text(if (advanced) "Advanced ▴" else "Advanced ▾")
                }
                if (advanced) {
                    Text(
                        "Blank = current setting. Gain/rate changes may restart reception.",
                        fontSize = 12.sp,
                    )
                    OutlinedTextField(
                        sql,
                        onValueChange = { sql = it },
                        label = { Text("Squelch · dBFS / off / blank") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        gain,
                        onValueChange = { gain = it },
                        label = { Text("Tuner gain index / auto / blank") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text("Sample rate", fontSize = 12.sp)
                    val deviceState by dev.carpathian.sdr.RadioService.radio.state.collectAsState()
                    val caps = dev.carpathian.sdr.rememberReceiverCapabilities(deviceState)
                    val center =
                        runCatching {
                                FrequencyInput.parseMhz(frequency, FrequencyInput.RADIO_RANGE_HZ)
                            }
                            .getOrDefault(channel.freqHz)
                    val choices = dev.carpathian.sdr.receiverRateChoices(caps, center)
                    FlowRow {
                        FilterChip(
                            selected = rate == null,
                            onClick = { rate = null },
                            label = { Text("Current") },
                        )
                        choices.forEach { choice ->
                            FilterChip(
                                selected = rate == choice.rate,
                                onClick = { rate = choice.rate },
                                label = { Text(choice.label) },
                            )
                        }
                    }
                    rate
                        ?.takeIf { saved -> choices.none { it.rate == saved } }
                        ?.let { saved ->
                            Text(
                                "Saved rate ${dev.carpathian.sdr.core.formatIqRate(saved)} unavailable at this frequency",
                                fontSize = 12.sp,
                            )
                        }
                    Text("AM AGC", fontSize = 12.sp)
                    FlowRow {
                        listOf<Boolean?>(null, true, false).forEach { v ->
                            FilterChip(
                                selected = agc == v,
                                onClick = { agc = v },
                                label = {
                                    Text(
                                        when (v) {
                                            true -> "On"
                                            false -> "Off"
                                            null -> "Current"
                                        }
                                    )
                                },
                            )
                        }
                    }
                    if (channel.legacySnapshot != null)
                        Text(
                            "Imported saved station: existing audio, view, step and lock settings are retained.",
                            fontSize = 12.sp,
                        )
                }
            }
        }
    }
}
