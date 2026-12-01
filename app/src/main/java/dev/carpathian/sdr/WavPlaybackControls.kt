package dev.carpathian.sdr

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.carpathian.sdr.core.WavPhase
import dev.carpathian.sdr.core.WavPlaybackState

internal fun audioTime(ms: Long): String =
    "%d:%02d".format(java.util.Locale.US, ms / 60000, ms / 1000 % 60)

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun WavPlaybackControls(
    state: WavPlaybackState,
    onToggle: () -> Unit,
    onStop: () -> Unit,
    onSeek: (Long) -> Unit,
) {
    if (state.path.isBlank()) return
    var dragging by remember(state.path) { mutableStateOf(false) }
    var draft by remember(state.path) { mutableFloatStateOf(0f) }
    Text(state.name, style = MaterialTheme.typography.titleSmall)
    Text(state.status, fontSize = 12.sp)
    if (state.durationMs > 0) {
        Text(
            "${audioTime(state.positionMs)} / ${audioTime(state.durationMs)} · ${state.sampleRate} Hz · ${if(state.channels==1) "mono" else "stereo → mono"}",
            fontSize = 12.sp,
        )
        Slider(
            value =
                if (dragging) draft.coerceIn(0f, state.durationMs.toFloat())
                else state.positionMs.toFloat().coerceIn(0f, state.durationMs.toFloat()),
            onValueChange = {
                dragging = true
                draft = it
            },
            onValueChangeFinished = {
                if (dragging) onSeek(draft.toLong())
                dragging = false
            },
            valueRange = 0f..state.durationMs.toFloat(),
            enabled = state.phase in listOf(WavPhase.PLAYING, WavPhase.PAUSED),
        )
    }
    if (state.active)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilledTonalButton(
                onClick = onToggle,
                enabled = state.phase in listOf(WavPhase.PLAYING, WavPhase.PAUSED),
            ) {
                Text(if (state.phase == WavPhase.PAUSED) "Resume" else "Pause", maxLines = 1)
            }
            OutlinedButton(onClick = onStop) { Text("Stop WAV", maxLines = 1) }
        }
}
