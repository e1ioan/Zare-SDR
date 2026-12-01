package dev.carpathian.sdr

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import dev.carpathian.sdr.core.signalid.*
import java.util.Locale
import kotlin.math.*

@Composable
internal fun SpectrogramTextAlerts(monitor: SpectrogramTextMonitor) {
    val state by monitor.ui.collectAsState()
    state.viewer?.let { clip ->
        key(clip) {
            InspectorDialog(monitor::closeViewer) {
                val frames by clip.frames.collectAsState()
                val done by clip.finished.collectAsState()
                Text(
                    "%.6f MHz · %s"
                        .format(
                            Locale.US,
                            clip.hz / 1e6,
                            if (done) "Received audio" else "Receiving…",
                        )
                )
                val saveStatus by clip.saveStatus.collectAsState()
                saveStatus?.let { Text(it, style = MaterialTheme.typography.labelSmall) }
                val end = frames / 8.0
                if (end >= 16) {
                    val start = max(0.0, clip.onset / 8.0 - 48)
                    InspectorRange(
                        SignalTimeRange(0.0, end),
                        SignalTimeRange(start, min(end, start + 1000)),
                        true,
                        SpectrogramView.FM_AUDIO,
                        growing = true,
                    ) { range, _ ->
                        clip.spectrum(range)
                    }
                }
            }
        }
    }
    if (state.viewer == null)
        state.alert?.let { clip ->
            Popup(alignment = Alignment.BottomCenter) {
                Surface(
                    tonalElevation = 6.dp,
                    shape = MaterialTheme.shapes.medium,
                    modifier = Modifier.navigationBarsPadding().padding(8.dp),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        TextButton(
                            onClick = { monitor.open(clip) },
                            modifier = Modifier.weight(1f, fill = false),
                        ) {
                            Column {
                                Text("Possible spectrogram text · View")
                                val count = state.pending.size
                                Text(
                                    "%.6f MHz".format(Locale.US, clip.hz / 1e6) +
                                        if (count > 1) " · $count waiting" else "",
                                    style = MaterialTheme.typography.labelSmall,
                                )
                            }
                        }
                        TextButton(onClick = { monitor.dismissAlert(clip) }) { Text("Dismiss") }
                    }
                }
            }
        }
    state.error?.let { message ->
        AlertDialog(
            onDismissRequest = monitor::clearError,
            title = { Text("Spectrogram monitor") },
            text = { Text(message) },
            confirmButton = { TextButton(onClick = monitor::clearError) { Text("Close") } },
        )
    }
}
