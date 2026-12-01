package dev.carpathian.sdr

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.carpathian.sdr.core.ReferenceIq
import dev.carpathian.sdr.core.SampleFormat
import java.util.Locale

internal enum class CaptureAction {
    OpenSstv,
    RecordWav,
    FinishWav,
    CaptureSigMf,
    ImportWav,
    ImportIq,
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun CaptureToolsContent(
    state: RadioState,
    fileBusy: Boolean,
    iqDurationSeconds: Int,
    onIqDuration: (Int) -> Unit,
    onAction: (CaptureAction) -> Unit,
) {

    TextButton(onClick = { onAction(CaptureAction.OpenSstv) }) { Text("Open SSTV decoder") }
    Text("WAV audio", style = MaterialTheme.typography.titleMedium)
    Text(state.recordingStatus, fontSize = 12.sp)
    Text(
        "%d:%02d · %.2f MB"
            .format(
                Locale.US,
                state.recordingFrames / 64000 / 60,
                state.recordingFrames / 64000 % 60,
                state.recordingFrames * 2 / 1e6,
            ),
        fontSize = 12.sp,
    )
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(
            onClick = { onAction(CaptureAction.RecordWav) },
            enabled =
                !state.tuningLocked &&
                    state.running &&
                    !state.audioRecording &&
                    !state.audioFinalizing &&
                    !fileBusy,
        ) {
            Text("Record WAV")
        }
        OutlinedButton(
            onClick = { onAction(CaptureAction.FinishWav) },
            enabled = state.audioRecording,
        ) {
            Text("Finish WAV")
        }
    }
    Text(
        "64 kHz mono PCM16 · max 30 min. Retuning or changing receiver settings ends the file. Volume, mute and squelch do not affect recordings.",
        fontSize = 12.sp,
    )
    HorizontalDivider()
    Text("SigMF recording", style = MaterialTheme.typography.titleMedium)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        ReferenceIq.CAPTURE_DURATIONS.forEach { seconds ->
            FilterChip(
                selected = iqDurationSeconds == seconds,
                onClick = { onIqDuration(seconds) },
                enabled = !state.tuningLocked && !state.capturing && !fileBusy,
                label = { Text("$seconds s") },
            )
        }
    }
    Text(
        "%.2f MB · %.3f MS/s"
            .format(
                Locale.US,
                state.config.sampleRate.toDouble() *
                    state.iqFormat.bytesPerComplex *
                    iqDurationSeconds / 1e6,
                state.config.sampleRate / 1e6,
            ),
        fontSize = 12.sp,
    )
    Text(state.captureStatus, fontSize = 12.sp)
    val canCapture =
        !state.tuningLocked && state.running && !state.replay && !state.capturing && !fileBusy
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(
            onClick = { onAction(CaptureAction.CaptureSigMf) },
            enabled = canCapture && state.iqFormat in setOf(SampleFormat.CU8, SampleFormat.CS16_LE),
        ) {
            Text("Capture SigMF")
        }
    }
    Text("Stop reception to replay in Library.", fontSize = 12.sp)
    HorizontalDivider()
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        TextButton(onClick = { onAction(CaptureAction.ImportWav) }, enabled = !fileBusy) {
            Text("Import WAV")
        }
        TextButton(
            onClick = { onAction(CaptureAction.ImportIq) },
            enabled = !fileBusy && !state.capturing,
        ) {
            Text("Import IQ")
        }
    }
    Text(
        "Import: WAV PCM 8/16/24/32-bit or float 32/64-bit (including extensible), mono/stereo, 8–96 kHz, max 30 min/512 MiB; IQ ASDRIQ01/02 or SigMF archive, max 60 s.",
        fontSize = 12.sp,
    )
}
