package dev.carpathian.sdr

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

@Composable
internal fun SpectrogramHelpMenu() {
    var expanded by remember { mutableStateOf(false) }
    var help by rememberSaveable { mutableStateOf(false) }
    Box {
        IconButton(
            onClick = { expanded = true },
            modifier = Modifier.semantics { contentDescription = "Spectrogram help menu" },
        ) {
            Text("⋮", style = MaterialTheme.typography.titleLarge)
        }
        DropdownMenu(expanded, onDismissRequest = { expanded = false }) {
            DropdownMenuItem(
                text = { Text("What is this?") },
                onClick = {
                    expanded = false
                    help = true
                },
            )
        }
    }
    if (help)
        ReceiverPanel(
            "Spectrogram text",
            false,
            { help = false },
            fullWindow = true,
            dismissLabel = "Got it",
        ) {
            Text(
                "Zare turns letters into tones that draw the message on a spectrogram. Time runs left to right, with higher tones at the top."
            )
            Text("Send from the first phone", style = MaterialTheme.typography.titleSmall)
            Text(
                "In Library, choose ⋮ → Create spectrogram text → Audio WAV. Type your message and save it. Set the radio to analog FM. Hold the phone’s speaker near its microphone, or connect a radio audio interface. Hold push-to-talk, tap Play WAV on the saved item, and release push-to-talk after the tones finish."
            )
            Text("Read on the second phone", style = MaterialTheme.typography.titleSmall)
            Text(
                "Connect an SDR and tune Zare to the same frequency. Select NFM, start reception and open Radio’s ⋮ → Decoders → Spectrogram → Detect spectrogram text before the sender plays the WAV. Tap the alert to see the first letters. Use Later or drag the slider to read the rest as it arrives. To keep each message, enable Auto-save spectrogram WAV in the same Spectrogram submenu before it arrives. In Library, choose Play WAV to hear it or View spectrogram to read it."
            )
            Text(
                "To look live, long-press the signal on Radio’s spectrum and choose Spectrogram → FM audio. Use Capture again during the tones for another two-second snapshot."
            )
        }
}
