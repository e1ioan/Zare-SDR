package dev.carpathian.sdr

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import dev.carpathian.sdr.core.decoders.PacketReport
import java.util.Locale

@Composable
internal fun AcarsSelectionSummary(report: PacketReport?, onDetails: () -> Unit) {
    if (report == null) {
        Text(
            "No validated message selected",
            Modifier.padding(12.dp),
            style = MaterialTheme.typography.bodyMedium,
        )
        return
    }
    val block = acarsBlock(report)
    Card(
        onClick = onDetails,
        colors = CardDefaults.cardColors(containerColor = receiverSurface(Color(0xFF203443))),
    ) {
        Column(
            Modifier.fillMaxWidth().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text("Message", style = MaterialTheme.typography.titleMedium)
            Text(
                acarsVisible(block.flightId?.takeIf { it.isNotBlank() } ?: block.address),
                style = MaterialTheme.typography.headlineSmall,
            )
            Text(
                acarsChannel(report)?.let { "%.3f MHz".format(Locale.US, it / 1e6) }
                    ?: "Audio · RF unknown"
            )
            Text(
                acarsVisible(block.text).ifBlank { "Validated control / unsupported text block" },
                maxLines = 5,
            )
            Text(
                "BCS and odd parity validated · tap for details",
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}
