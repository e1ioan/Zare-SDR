package dev.carpathian.sdr

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.carpathian.sdr.channels.*
import dev.carpathian.sdr.core.*
import dev.carpathian.sdr.core.decoders.voice.VoiceSnapshot
import java.util.Locale
import kotlinx.coroutines.flow.catch

internal fun dmrChannelName(catalog: ChannelCatalog, hz: Long, mode: DemodMode): String? {
    val matches = catalog.channels.filter { it.freqHz == hz && it.mode == mode }
    return if (matches.size == 1) matches.single().name
    else if (matches.size > 1) "Multiple channels" else null
}

@Composable
internal fun DmrActivityIcon(active: Boolean, description: String, modifier: Modifier = Modifier) {
    Icon(
        painterResource(if (active) R.drawable.ic_dmr_call_active else R.drawable.ic_dmr_call_idle),
        description,
        modifier.size(24.dp),
        tint =
            if (active) MaterialTheme.colorScheme.primary
            else MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
internal fun DmrStatusStrip(
    state: VoiceSnapshot,
    radio: RadioState?,
    calls: DmrCallTimelineSnapshot,
    onEnabled: (Boolean) -> Unit,
    onDiagnostics: () -> Unit,
) {
    val context = LocalContext.current.applicationContext
    val catalogFlow =
        remember(context) {
            ChannelRepository(ChannelDatabase.get(context)).catalog.catch { emit(ChannelCatalog()) }
        }
    val catalog by catalogFlow.collectAsStateWithLifecycle(ChannelCatalog())
    val hz = radio?.let { it.config.frequencyHz + it.channelOffsetHz } ?: state.source?.channelHz
    val name = hz?.let { dmrChannelName(catalog, it, radio?.receiver?.mode ?: DemodMode.NFM) }
    val frequency = hz?.let { "%.6f MHz".format(Locale.US, it / 1e6) }
    val active = calls.calls.any { it.isCurrent(state) }
    val signalling = dmrSignalHeadline(state, active)
    val status =
        when {
            !state.enabled -> "Decoder off"
            state.failure != null -> state.failure!!
            active -> "Call active"
            signalling != null -> signalling
            state.finished -> "Input ended"
            state.source == null -> "Waiting for compatible input"
            else -> state.status
        }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = onDiagnostics) { DmrActivityIcon(active, status) }
        Column(Modifier.weight(1f).padding(horizontal = 4.dp)) {
            Text(
                name ?: frequency ?: "No channel",
                style = MaterialTheme.typography.titleMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (name != null && frequency != null)
                Text(
                    frequency,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                )
            if (signalling != null) Text(signalling, style = MaterialTheme.typography.bodySmall)
        }
        Switch(
            state.enabled,
            onCheckedChange = onEnabled,
            enabled = radioControlsUnlocked(),
            modifier =
                Modifier.padding(end = 4.dp).semantics { contentDescription = "Enable DMR decoder" },
        )
    }
}
