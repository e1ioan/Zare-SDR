package dev.carpathian.sdr

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import dev.carpathian.sdr.core.StationPreset

/** Key the request itself: an already-matching target must also release the UI gate. */
@Composable
internal fun BandRestoreCompletion(
    target: StationPreset?,
    restored: Boolean,
    starting: Boolean,
    running: Boolean,
    onComplete: (StationPreset) -> Unit,
    onAbandon: () -> Unit,
) {
    LaunchedEffect(target, restored, starting, running) {
        if (target != null) {
            if (restored) onComplete(target) else if (!starting && !running) onAbandon()
        }
    }
}
