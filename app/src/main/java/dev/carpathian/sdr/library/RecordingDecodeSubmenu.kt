package dev.carpathian.sdr.library

import androidx.compose.foundation.layout.Box
import androidx.compose.material3.*
import androidx.compose.runtime.*
import dev.carpathian.sdr.DecoderMenuItems
import dev.carpathian.sdr.core.LibraryItem

/** One submenu; its decoder groups remain flat and use the common ordering/dividers. */
@Composable
internal fun RecordingDecodeSubmenu(
    item: LibraryItem,
    repository: LibraryRepository,
    enabled: Boolean,
    onSelect: (String) -> Unit,
) {
    var expanded by remember(item.id) { mutableStateOf(false) }
    Box {
        DropdownMenuItem(
            text = { Text("Decode with ›") },
            enabled = enabled,
            onClick = { expanded = true },
        )
        DropdownMenu(expanded, { expanded = false }) {
            val choices = recordingChoices(repository, item)
            if (choices.isNullOrEmpty())
                DropdownMenuItem(
                    text = {
                        Text(if (choices == null) "Reading recording…" else "No eligible decoder")
                    },
                    enabled = false,
                    onClick = {},
                )
            else
                DecoderMenuItems(
                    available = choices,
                    active = null,
                    flatGroups = true,
                    summaryLabel = "Replay decoder",
                    enabled = enabled,
                    onSelect = {
                        expanded = false
                        onSelect(it)
                    },
                )
        }
    }
}
