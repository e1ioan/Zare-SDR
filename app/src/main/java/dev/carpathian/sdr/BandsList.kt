package dev.carpathian.sdr

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import dev.carpathian.sdr.core.*
import java.util.Locale
import java.util.UUID

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun BandsList(
    store: EditableBands,
    fullscreen: Boolean,
    enabled: Boolean,
    onSelect: (BandShortcut, Boolean) -> Unit,
) {
    var editing by remember { mutableStateOf<BandShortcut?>(null) }
    var adding by remember { mutableStateOf(false) }
    store.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    var deleted by remember { mutableStateOf<EditableBands.Deleted?>(null) }
    var failure by remember { mutableStateOf<String?>(null) }
    var restored by remember { mutableIntStateOf(0) }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        BandRegionSettings(store)
        TextButton(onClick = { adding = true }) { Text("Add band") }
        if (store.deletedPresetCount > 0)
            TextButton(
                onClick = {
                    try {
                        val count = store.deletedPresetCount
                        store.applyRegions(store.regions, restoreDeleted = true)
                        restored = count
                        failure = null
                    } catch (e: Exception) {
                        failure = e.message ?: "Cannot restore bands"
                    }
                }
            ) {
                Text("Restore deleted built-in bands (${store.deletedPresetCount})")
            }
    }
    if (restored > 0)
        Text(
            "Restored $restored built-in ${if (restored == 1) "band" else "bands"}. Choose their regions to show them."
        )
    failure?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    deleted
        ?.takeIf { store.isDeleted(it.band.id) }
        ?.let { last ->
            Text("Deleted ${last.band.band.label}")
            TextButton(
                onClick = {
                    try {
                        store.undo(last)
                        deleted = null
                        failure = null
                    } catch (e: Exception) {
                        failure = e.message ?: "Cannot restore band"
                    }
                }
            ) {
                Text("Undo")
            }
        }
    if (store.entries.isEmpty()) Text("Add a band here or choose Band regions.")
    val (mine, presets) =
        remember(store.entries) { store.entries.partition { store.isPersonal(it.id) } }
    LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        listOf("My bands" to mine, "Preset bands" to presets).forEach { (heading, bands) ->
            if (bands.isNotEmpty())
                item(key = "heading:$heading") {
                    Text(heading, style = MaterialTheme.typography.titleSmall)
                }
            items(bands, key = { "band:${it.id}" }) { band ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = { onSelect(band, false) },
                        enabled = enabled,
                        modifier = Modifier.weight(1f),
                    ) {
                        Column(Modifier.fillMaxWidth()) {
                            Text(band.band.label)
                            Text(
                                "%s–%s MHz · %s · %s"
                                    .format(
                                        Locale.US,
                                        bandMHz(band.band.low),
                                        bandMHz(band.band.high),
                                        band.receiver.mode,
                                        KnownBands.stepLabel(band.stepHz),
                                    ),
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    }
                    var menu by remember(band.id) { mutableStateOf(false) }
                    Box {
                        TextButton(
                            onClick = { menu = true },
                            modifier = Modifier.semantics { contentDescription = "Band menu" },
                        ) {
                            Text("⋮")
                        }
                        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                            DropdownMenuItem(
                                text = { Text("Edit") },
                                onClick = {
                                    menu = false
                                    editing = band
                                },
                            )
                            DropdownMenuItem(
                                text = { Text("Tune defaults") },
                                enabled = enabled,
                                onClick = {
                                    menu = false
                                    onSelect(band, true)
                                },
                            )
                            DropdownMenuItem(
                                text = { Text("Delete band") },
                                onClick = {
                                    menu = false
                                    try {
                                        deleted = store.delete(band)
                                        restored = 0
                                        failure = null
                                    } catch (e: Exception) {
                                        failure = e.message ?: "Cannot delete band"
                                    }
                                },
                            )
                        }
                    }
                }
            }
        }
    }
    if (adding || editing != null)
        BandEditor(
            editing,
            fullscreen,
            onDismiss = {
                editing = null
                adding = false
            },
            onSave = { value ->
                store.save(value)
                editing = null
                adding = false
            },
        )
}

private fun bandMHz(hz: Long) =
    java.math.BigDecimal.valueOf(hz, 6).stripTrailingZeros().toPlainString()

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BandEditor(
    original: BandShortcut?,
    fullscreen: Boolean,
    onDismiss: () -> Unit,
    onSave: (BandShortcut) -> Unit,
) {
    fun mhz(hz: Long?) = hz?.let(::bandMHz) ?: ""
    var name by remember { mutableStateOf(original?.band?.label ?: "") }
    var low by remember { mutableStateOf(mhz(original?.band?.low)) }
    var high by remember { mutableStateOf(mhz(original?.band?.high)) }
    var entry by remember { mutableStateOf(mhz(original?.entryHz)) }
    var step by remember { mutableStateOf((original?.stepHz ?: 12500).toString()) }
    var mode by remember { mutableStateOf(original?.receiver?.mode ?: DemodMode.NFM) }
    var error by remember { mutableStateOf<String?>(null) }
    ReceiverPanel(if (original == null) "Add band" else "Edit band", fullscreen, onDismiss) {
        OutlinedTextField(name, { name = it }, label = { Text("Name") }, singleLine = true)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(
                low,
                { low = it },
                label = { Text("From MHz") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                singleLine = true,
                modifier = Modifier.weight(1f),
            )
            OutlinedTextField(
                high,
                { high = it },
                label = { Text("To MHz") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                singleLine = true,
                modifier = Modifier.weight(1f),
            )
        }
        OutlinedTextField(
            entry,
            { entry = it },
            label = { Text("Start MHz") },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
            singleLine = true,
        )
        OutlinedTextField(
            step,
            { step = it },
            label = { Text("Step Hz") },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            singleLine = true,
        )
        FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            DemodMode.entries.forEach { m ->
                FilterChip(selected = mode == m, onClick = { mode = m }, label = { Text(m.name) })
            }
        }
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        Text(
            "Defaults apply when no tuning is remembered.",
            style = MaterialTheme.typography.bodySmall,
        )
        Button(
            onClick = {
                try {
                    onSave(
                        BandShortcut(
                            FrequencyBand(
                                FrequencyInput.parseMhz(low),
                                FrequencyInput.parseMhz(high),
                                name.trim(),
                            ),
                            FrequencyInput.parseMhz(entry),
                            (original?.receiver ?: ReceiverSettings()).copy(mode = mode),
                            step.toLong(),
                            original?.id ?: UUID.randomUUID().toString(),
                        )
                    )
                } catch (e: Exception) {
                    error = e.message ?: "Check band settings"
                }
            }
        ) {
            Text("Save")
        }
    }
}
