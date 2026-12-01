package dev.carpathian.sdr

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.util.Locale

/** Explicit switch command only; opening the details workspace never tunes or starts a source. */
internal fun applyRdsWorkspaceEnabled(
    value: Boolean,
    commands: RadioUserCommands,
    onEnabled: (Boolean) -> Unit,
): String? =
    runCatching {
            commands.requireUnlocked()
            onEnabled(value)
        }
        .exceptionOrNull()
        ?.message

@Composable
internal fun RdsWorkspace(
    fullscreen: Boolean,
    onDismiss: () -> Unit,
    onEnabled: (Boolean) -> Unit,
) {
    val radio by RadioService.radio.state.collectAsStateWithLifecycle()
    val state by RadioService.radio.rds.state.collectAsStateWithLifecycle()
    var page by rememberSaveable { mutableIntStateOf(0) }
    var error by remember { mutableStateOf<String?>(null) }
    val station = state.station
    val transport: @Composable () -> Unit = {
        DecoderStatus(
            (station?.ps?.takeIf { it.isNotBlank() }?.let { "$it · " } ?: "") +
                "%.3f MHz"
                    .format(Locale.US, (radio.config.frequencyHz + radio.channelOffsetHz) / 1e6) +
                "\n" +
                state.status,
            state.enabled,
        ) {
            error = applyRdsWorkspaceEnabled(it, RadioService.radio.userCommands, onEnabled)
        }
    }
    val tabs: @Composable () -> Unit = {
        DecoderTabs(listOf("Station", "Diagnostics"), page) { page = it }
    }
    val summary: @Composable () -> Unit = {
        Card(
            colors = CardDefaults.cardColors(containerColor = receiverSurface(Color(0xFF203443)))
        ) {
            Column(
                Modifier.fillMaxWidth().padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    station?.ps?.takeIf { it.isNotBlank() } ?: "RDS station",
                    style = MaterialTheme.typography.headlineSmall,
                )
                Text(
                    "PI ${station?.pi?.let { "%04X".format(Locale.US, it) } ?: "—"} · PTY ${station?.pty ?: "—"}"
                )
                Text(state.status, style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
    val body: @Composable (Modifier) -> Unit = { modifier ->
        Column(
            modifier.verticalScroll(rememberScrollState()).padding(8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (page == 1) SelectionContainer { Text(state.diagnosticText()) }
            else {
                Text("Radio text", style = MaterialTheme.typography.titleMedium)
                SelectionContainer {
                    Text(
                        station?.radioText?.takeIf { it.isNotBlank() }
                            ?: when {
                                !state.enabled -> "RDS is off"
                                !radio.running -> "Start a compatible WFM source on Radio"
                                else -> "Waiting for complete radio text"
                            },
                        style = MaterialTheme.typography.bodyLarge,
                    )
                }
                Text(
                    "Traffic programme: ${station?.tp?.let { if (it) "Yes" else "No" } ?: "Unknown"}"
                )
                Text(
                    "Traffic announcement: ${station?.ta?.let { if (it) "Yes" else "No" } ?: "Unknown"}"
                )
            }
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        }
    }
    DecoderWorkspace("RDS", fullscreen, onDismiss, actions = {}, status = transport) {
        if (decoderLandscape())
            DecoderLandscapeBody(results = body) {
                Column(
                    Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    summary()
                    tabs()
                }
            }
        else {
            summary()
            tabs()
            body(Modifier.weight(1f).fillMaxWidth())
        }
    }
}
