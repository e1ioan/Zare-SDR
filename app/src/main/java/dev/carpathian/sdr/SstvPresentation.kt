package dev.carpathian.sdr

import android.view.ViewGroup
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SstvRecordingControls(controller: SstvRecordingController, enabled: Boolean) {
    val state by controller.state.collectAsStateWithLifecycle()
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalArrangement = Arrangement.Center,
    ) {
        TextButton(
            onClick = { if (state.recording) controller.stop() else controller.startManual() },
            enabled = state.recording || (enabled && state.available),
        ) {
            Text(if (state.recording) "■ Stop WAV" else "● Record WAV")
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Auto record", style = MaterialTheme.typography.labelLarge)
            Spacer(Modifier.width(6.dp))
            Switch(state.auto, onCheckedChange = controller::setAuto)
        }
    }
    Text(
        if (state.recording)
            "REC · ${state.frames / state.rate}s · pre-roll ${state.preRollMillis} ms"
        else state.message,
        style = MaterialTheme.typography.labelSmall,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        color =
            if (state.recording) MaterialTheme.colorScheme.error
            else MaterialTheme.colorScheme.onSurfaceVariant,
    )
}
