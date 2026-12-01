package dev.carpathian.sdr

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.Locale

internal enum class DiagnosticAction {
    RefreshUsb,
    ExportLog,
    SwitchUsb,
    GetDriver,
    IdentifyRsp,
    DecoderPerformance,
}

/** Diagnostics and stopped-session test controls. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun DiagnosticsContent(
    state: RadioState,
    source: String,
    usbText: String,
    onAction: (DiagnosticAction) -> Unit,
) {
    Text("Zare ${BuildConfig.VERSION_NAME} · $source", style = MaterialTheme.typography.titleSmall)
    Text(usbText, fontSize = 12.sp)
    Text(state.status)
    Text(state.audioStatus, fontSize = 12.sp)
    if (state.usbInputDiagnostics.isNotBlank()) Text(state.usbInputDiagnostics, fontSize = 12.sp)
    Text(
        "Hardware %.6f MHz · channel offset %+d Hz"
            .format(Locale.US, state.config.frequencyHz / 1e6, state.channelOffsetHz),
        fontSize = 12.sp,
    )
    Text(
        "%.1f s   •   %.4f MS/s   •   %.2f MB/s"
            .format(
                Locale.US,
                state.seconds,
                state.measuredMsps,
                state.measuredMsps * state.iqFormat.bytesPerComplex,
            )
    )
    Text(
        "${state.samples} complex samples\n" +
            "Read stalls (>250 ms): ${state.stalls} · max gap: ${"%.1f".format(Locale.US,state.maxGapMs)} ms\n" +
            "Display frames replaced: ${state.skippedFrames}\n" +
            "Connections: ${state.connections} · errors: ${state.errors}\n" +
            (if (state.rsp) "RSP sample-counter gaps are reported above."
            else "Hardware sample loss: unknown"),
        fontSize = 12.sp,
    )
    Text(
        "Audio buffer: ${"%.1f".format(Locale.US,state.audioQueuedMs)} ms · clock: ${state.audioClockPpm} ppm\nAudio starvation events: ${state.audioUnderruns} · dropped PCM frames: ${state.audioOverruns}\nAAudio xruns: ${state.audioXruns} · dropped pool ingress IQ samples: ${state.audioIqDropped}",
        fontSize = 12.sp,
    )
    Text(
        "Expected: ${state.config.sampleRate/1e6} MS/s (${state.config.sampleRate*state.iqFormat.bytesPerComplex/1e6} MB/s). Ten-minute target: ${state.config.sampleRate*600L} samples. Levels are relative dBFS, not calibrated dBm.",
        fontSize = 12.sp,
    )
    val performanceIds by RadioService.selection.performanceDecoders.collectAsState()
    if (state.running) {
        var performance by remember(state.sourceId) { mutableStateOf("") }
        LaunchedEffect(state.sourceId) {
            while (true) {
                performance = RadioService.radio.consumerPerformance()
                kotlinx.coroutines.delay(1000)
            }
        }
        Text(performance, fontSize = 11.sp)
        if (BuildConfig.DEBUG && !state.replay && !state.simulated)
            TextButton(onClick = { onAction(DiagnosticAction.DecoderPerformance) }) {
                Text(
                    if (performanceIds.isEmpty()) "Run all eligible decoders"
                    else "End decoder check · ${performanceIds.joinToString()}"
                )
            }
    }
    Text("External USB uses the separate SDR Driver app.", fontSize = 11.sp)
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        TextButton(onClick = { onAction(DiagnosticAction.RefreshUsb) }) { Text("Refresh USB") }
        TextButton(onClick = { onAction(DiagnosticAction.ExportLog) }) {
            Text("Export compact log")
        }
    }
    TextButton(onClick = { onAction(DiagnosticAction.SwitchUsb) }) {
        Text("Switch built-in / external USB driver")
    }
    TextButton(onClick = { onAction(DiagnosticAction.GetDriver) }) { Text("Get SDR Driver") }
    if (BuildConfig.DEBUG) {
        TextButton(onClick = { onAction(DiagnosticAction.IdentifyRsp) }) {
            Text("RSP1A / RSP1B USB diagnostics")
        }
        Text("Stops reception while the USB test is open.", fontSize = 11.sp)
    }
}
