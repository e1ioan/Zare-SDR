package dev.carpathian.sdr

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.carpathian.sdr.core.decoders.voice.*
import java.util.Locale

@Composable
internal fun DmrSignallingPanel(state: VoiceSnapshot, fullscreen: Boolean, dismiss: () -> Unit) {
    ReceiverPanel("DMR signaling", fullscreen, onDismiss = dismiss, scrollable = false) {
        if (state.signalHistory.isEmpty()) Text("Waiting for verified signaling")
        else
            LazyColumn {
                items(state.signalHistory) { entry ->
                    Column(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
                        val o = entry.observation
                        val title =
                            when (o) {
                                is DmrIdleObservation -> "Repeater idle · CC${o.color}"
                                is DmrShortControl -> o.description()
                                is DmrControlBlock -> o.description()
                            }
                        Text(title, style = MaterialTheme.typography.titleSmall)
                        val body =
                            when (o) {
                                is DmrIdleObservation ->
                                    buildString {
                                        append(
                                            "TS1 ${o.slot1Bursts} · TS2 ${o.slot2Bursts} idle bursts"
                                        )
                                        if (o.possibleBeacon) append(" · Possible roaming beacon")
                                    }
                                is DmrShortControl ->
                                    "Short LC 0x${o.value.toString(16).uppercase().padStart(7,'0')} · ${entry.repetitions} received"
                                is DmrControlBlock ->
                                    "${o.fields()} · ${o.hex.uppercase()} · ${entry.repetitions} received"
                            }
                        SelectionContainer {
                            Text(body, style = MaterialTheme.typography.bodyMedium)
                        }
                        state.source?.clock?.let { clock ->
                            val duration =
                                (o.last.sample - entry.first.sample +
                                    (o.last.third - entry.first.third) / 3.0) / clock.sampleRate
                            if (duration > 0)
                                Text(
                                    "%.2f s between observations".format(Locale.US, duration),
                                    style = MaterialTheme.typography.bodySmall,
                                )
                        }
                        Text(
                            "IQ ${entry.first.sample}+${entry.first.third}/3 → ${o.last.sample}+${o.last.third}/3",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    HorizontalDivider()
                }
            }
    }
}
