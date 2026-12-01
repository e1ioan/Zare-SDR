package dev.carpathian.sdr

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import dev.carpathian.sdr.core.RegionalBands

@Composable
internal fun BandRegionSettings(store: EditableBands) {
    var open by rememberSaveable { mutableStateOf(false) }
    OutlinedButton(onClick = { open = true }) { Text("Band regions") }
    if (!open) return
    var selected by rememberSaveable { mutableStateOf(ArrayList(store.regions.selected)) }
    var restoreDeleted by rememberSaveable { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val selection = store.regions.copy(selected = selected.toSet())
    AlertDialog(
        onDismissRequest = { open = false },
        title = { Text("Band regions") },
        text = {
            Column {
                Text("Choose any combination. My bands are always shown.")
                Text(
                    "${store.count(selection, restoreDeleted)} bands will be shown",
                    style = MaterialTheme.typography.bodySmall,
                )
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                LazyColumn {
                    if (store.deletedPresetCount > 0)
                        item {
                            TextButton(onClick = { restoreDeleted = !restoreDeleted }) {
                                Text(
                                    if (restoreDeleted) "Undo restore"
                                    else
                                        "Restore deleted built-in bands (${store.deletedPresetCount})"
                                )
                            }
                        }
                    items(RegionalBands.regions, key = { it.id }) { region ->
                        val checked = region.id in selected
                        Row(
                            Modifier.fillMaxWidth()
                                .toggleable(checked, role = Role.Checkbox) {
                                    selected =
                                        ArrayList(
                                            if (it) selected + region.id else selected - region.id
                                        )
                                }
                                .heightIn(min = 48.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Checkbox(checked, onCheckedChange = null)
                            Spacer(Modifier.width(12.dp))
                            Text(region.name)
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    try {
                        store.applyRegions(selection, restoreDeleted)
                        open = false
                    } catch (e: Exception) {
                        error = e.message ?: "Cannot save band regions"
                    }
                }
            ) {
                Text("Apply")
            }
        },
        dismissButton = { TextButton(onClick = { open = false }) { Text("Cancel") } },
    )
}
