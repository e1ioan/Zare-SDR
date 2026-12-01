package dev.carpathian.sdr

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.carpathian.sdr.core.decoders.*
import dev.carpathian.sdr.core.decoders.voice.*

@Composable
internal fun DmrUnverifiedContent(
    rows: List<VoiceUnverifiedFrame>,
    fullscreen: Boolean,
    clear: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var preview by remember { mutableStateOf<ReceivedMapFocus?>(null) }
    Column(modifier) {
        Text("UNVERIFIED · unreliable bytes and fields · separate history (100 frames)")
        TextButton(onClick = clear) { Text("Clear unverified frames") }
        LazyColumn(Modifier.weight(1f)) {
            items(rows) { frame ->
                Card(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                    Column(Modifier.padding(8.dp)) {
                        Text("UNVERIFIED · failed ${frame.check}")
                        Text(
                            "${frame.source.channelHz} Hz · slot ${frame.slot ?: "unknown"} · CC ${frame.color ?: "unknown"} (unreliable)"
                        )
                        Text(
                            "IQ ${frame.first.sample}+${frame.first.third}/3 → ${frame.last.sample}+${frame.last.third}/3 · ${frame.source.clock.sampleRate} samples/s"
                        )
                        val utc =
                            runCatching { frame.source.clock.utcMillis(frame.last.sample) }
                                .getOrNull()
                        Text(
                            if (utc == null)
                                "Time: original IQ ${frame.last.sample.toDouble() / frame.source.clock.sampleRate} s from sample zero"
                            else "Received: ${java.time.Instant.ofEpochMilli(utc)}"
                        )
                        Text(
                            "Source ${frame.source.clock.sourceId} · segment ${frame.source.clock.segmentId}"
                        )
                        Text(
                            "IDs ${frame.radio ?: "unknown"} → ${frame.destination ?: "unknown"} (unreliable)"
                        )
                        if (frame.check == VoiceFailedCheck.FEC)
                            Text("Raw packed 196 air bits; unused final bits are zero.")
                        SelectionContainer {
                            Text(frame.rawHex(), style = MaterialTheme.typography.bodySmall)
                        }
                        var result by remember(frame) { mutableStateOf<String?>(null) }
                        TextButton(
                            onClick = {
                                val p = DmrReceivedCoordinates.previewUnverified(frame.copyRaw())
                                if (p == null)
                                    result = "No recognizable coordinates in these unreliable bytes"
                                else
                                    preview =
                                        ReceivedMapFocus(
                                            "unverified",
                                            "UNVERIFIED coordinates",
                                            ReceivedPosition(
                                                p.latitude,
                                                p.longitude,
                                                frame.source.clock,
                                                frame.last.sample,
                                            ),
                                        )
                            }
                        ) {
                            Text("Preview coordinates (UNVERIFIED)")
                        }
                        result?.let { Text(it) }
                    }
                }
            }
        }
    }
    preview?.let { focus ->
        ReceiverPanel(
            "UNVERIFIED coordinate preview",
            fullscreen,
            onDismiss = { preview = null },
            scrollable = false,
        ) {
            Text("Unreliable position. Temporary preview only; never added to targets or tracks.")
            ReceivedTargetMap(
                emptyList(),
                Modifier.fillMaxWidth().weight(1f),
                focus = focus,
                onSelect = {},
            )
        }
    }
}
