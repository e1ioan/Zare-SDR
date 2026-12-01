package dev.carpathian.sdr

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@Composable
internal fun SsdvImportDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val state by SsdvPacketImport.state.collectAsStateWithLifecycle()
    var length by rememberSaveable { mutableStateOf("256") }
    val parsed = length.toIntOrNull()?.takeIf { it in 52..256 }
    val launcher =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null && parsed != null) SsdvPacketImport.start(context, uri, parsed)
        }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Import SSDV packets") },
        text = {
            Column {
                Text(
                    "Raw concatenated SSDV packets, including each packet's 0x55 sync byte. No IQ, KISS, AX.25 envelope or hex text. Select the packet length used by the exporting tool."
                )
                OutlinedTextField(
                    length,
                    { length = it.take(3) },
                    enabled = !state.running,
                    label = { Text("Packet bytes (52–256)") },
                    singleLine = true,
                )
                Text(
                    "Wenet uses 256. Shorter variants require matching framing; satellite compatibility is not assumed. Maximum file size: 64 MiB."
                )
                if (state.message.isNotBlank()) Text(state.message)
            }
        },
        confirmButton = {
            LiveImageLayerAnchor()
            TextButton(
                enabled = parsed != null && !state.running,
                onClick = { launcher.launch(arrayOf("*/*")) },
            ) {
                Text("Choose packet file")
            }
        },
        dismissButton = {
            if (state.running)
                TextButton(onClick = SsdvPacketImport::cancel) { Text("Cancel import") }
            TextButton(onClick = onDismiss) { Text("Close") }
        },
    )
}
