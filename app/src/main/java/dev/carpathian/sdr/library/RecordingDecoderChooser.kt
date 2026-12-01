package dev.carpathian.sdr.library

import androidx.compose.foundation.layout.Box
import androidx.compose.material3.*
import androidx.compose.runtime.*
import dev.carpathian.sdr.DecoderMenuItems
import dev.carpathian.sdr.core.AssetKind

@Composable
internal fun RecordingDecoderChooser(
    item: dev.carpathian.sdr.core.LibraryItem,
    repository: LibraryRepository,
    enabled: Boolean,
    onSelect: (String) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    Box {
        TextButton(enabled = enabled, onClick = { open = true }) { Text("Decode…") }
        DropdownMenu(open, { open = false }) {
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
                    enabled = enabled,
                    summaryLabel = "Replay decoder",
                    onSelect = {
                        open = false
                        onSelect(it)
                    },
                )
        }
    }
}
