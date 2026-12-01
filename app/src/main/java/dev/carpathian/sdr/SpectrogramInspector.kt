package dev.carpathian.sdr

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.carpathian.sdr.core.signalid.*
import dev.carpathian.sdr.core.spectrogram.FileSpectrogram
import dev.carpathian.sdr.core.textpaint.PaintTarget
import dev.carpathian.sdr.library.LibraryRepository
import java.util.Locale
import kotlin.math.*
import kotlinx.coroutines.*

@Composable
internal fun InspectorDialog(close: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    Dialog(
        onDismissRequest = close,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = Modifier.fillMaxWidth().height(560.dp).testTag("spectrogram-dialog"),
            shape = MaterialTheme.shapes.large,
        ) {
            Column(Modifier.fillMaxWidth().padding(16.dp)) {
                Row(
                    horizontalArrangement = Arrangement.SpaceBetween,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        "Spectrogram",
                        style = MaterialTheme.typography.titleLarge,
                        modifier = Modifier.weight(1f),
                    )
                    SpectrogramHelpMenu()
                    TextButton(onClick = close) { Text("Close") }
                }
                Column(
                    Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
                    content = content,
                )
            }
        }
    }
}

@Composable
internal fun FileSpectrogramDialog(repository: LibraryRepository, id: String, close: () -> Unit) {
    InspectorDialog(close) {
        var source by remember(id) { mutableStateOf<FileSpectrogram?>(null) }
        var error by remember(id) { mutableStateOf<String?>(null) }
        LaunchedEffect(id) {
            try {
                source =
                    withContext(Dispatchers.IO) { FileSpectrogram.open(repository.playable(id)) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = e.message ?: "Cannot open recording."
            }
        }
        val file = source
        if (file == null) Text(error ?: "Opening recording…")
        else {
            var sectionIndex by rememberSaveable(id) { mutableIntStateOf(0) }
            val section = file.sections[sectionIndex]
            val hint = file.hint.takeIf { sectionIndex == 0 }
            if (!file.pcm)
                Text(
                    "%.6f MHz · recorded listening frequency"
                        .format(Locale.US, section.listeningHz / 1e6)
                )
            if (file.sections.size > 1) {
                Text(
                    "Segment ${sectionIndex+1} of ${file.sections.size} · source sample ${section.sourceStart}" +
                        (section.boundary?.let { " · $it" } ?: "")
                )
                Row {
                    TextButton(enabled = sectionIndex > 0, onClick = { sectionIndex-- }) {
                        Text("Previous segment")
                    }
                    TextButton(
                        enabled = sectionIndex < file.sections.lastIndex,
                        onClick = { sectionIndex++ },
                    ) {
                        Text("Next segment")
                    }
                }
            }
            val bounds = file.bounds(section)
            val initial =
                hint?.let {
                    SignalTimeRange(
                        it.first * 1000.0 / file.rate,
                        (it.first + it.length) * 1000.0 / file.rate,
                    )
                }
            key(id, sectionIndex) {
                InspectorRange(
                    bounds,
                    initial,
                    file.pcm,
                    if (hint?.target == PaintTarget.NFM) SpectrogramView.FM_AUDIO
                    else SpectrogramView.RF,
                ) { range, view ->
                    val context = currentCoroutineContext()
                    file.read(sectionIndex, range, view, hint?.widthHz ?: 20000) {
                        context.ensureActive()
                    }
                }
            }
        }
    }
}

@Composable
internal fun LiveSpectrogramDialog(view: IdentifyView, owner: SignalIdentification) {
    InspectorDialog(owner::dismiss) {
        Text("%.6f MHz · %d Hz channel".format(Locale.US, view.target, view.spectrumWidth))
        if (view.working) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (view.message.isNotBlank()) Text(view.message)
        val width = checkNotNull(view.spectrumWidth)
        TextButton(
            enabled = !view.working,
            onClick = { owner.captureSpectrum(view.target, if (width > 40000) 20000 else width) },
        ) {
            Text(if (width > 40000) "Capture at 20 kHz" else "Capture again")
        }
        val card = view.card
        val iq = card?.features?.analysisIq
        val env = card?.features?.envelope
        if (card != null && iq != null && env != null && env.endMs > env.startMs) {
            if (card.gaps > 0) Text("${card.gaps} gaps · showing the final contiguous segment")
            val bounds = SignalTimeRange(env.startMs, env.endMs)
            key(card.first, card.through) {
                val first = card.features.selectedStartMs ?: bounds.startMs
                InspectorRange(
                    bounds,
                    SignalTimeRange(first, first + 160),
                    false,
                    SpectrogramView.RF,
                ) { range, mode ->
                    iq.spectrogram(range, mode)
                }
            }
        } else if (card != null && !view.working) Text("No contiguous IQ windows available.")
    }
}

private data class InspectorFrame(
    val range: SignalTimeRange,
    val mode: SpectrogramView,
    val spectrum: BurstSpectrogram?,
    val message: String? = null,
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun InspectorRange(
    bounds: SignalTimeRange,
    initial: SignalTimeRange?,
    pcm: Boolean,
    defaultView: SpectrogramView,
    growing: Boolean = false,
    read: suspend (SignalTimeRange, SpectrogramView) -> BurstSpectrogram?,
) {
    var mode by rememberSaveable { mutableStateOf(defaultView) }
    val preferred =
        initial ?: SignalTimeRange(bounds.startMs, bounds.startMs + if (pcm) 1250 else 160)
    val startRange = preferred.fitted(bounds, 1.0)
    var start by rememberSaveable { mutableDoubleStateOf(startRange.startMs) }
    var width by rememberSaveable { mutableDoubleStateOf(startRange.widthMs) }
    var adjusted by rememberSaveable { mutableStateOf(false) }
    val range =
        if (growing && !adjusted) startRange
        else SignalTimeRange(start, start + width).fitted(bounds, 1.0)
    fun select(r: SignalTimeRange) {
        adjusted = true
        val fit = r.fitted(bounds, 1.0)
        start = fit.startMs
        width = fit.widthMs
    }
    if (!pcm)
        FlowRow {
            for (v in SpectrogramView.entries) FilterChip(
                selected = mode == v,
                onClick = { mode = v },
                label = { Text(v.label()) },
            )
        }
    // Publish the samples and their axes together. Moving the slider cancels only the read.
    var frame by remember { mutableStateOf<InspectorFrame?>(null) }
    LaunchedEffect(range, mode) {
        delay(65)
        frame =
            try {
                val result = withContext(Dispatchers.IO) { read(range, mode) }
                InspectorFrame(
                    range,
                    mode,
                    result,
                    if (result == null) "Too few measured samples. Select a longer interval."
                    else null,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                InspectorFrame(range, mode, null, e.message ?: "Cannot inspect interval.")
            }
    }
    val shown = frame
    val pending = shown?.range != range || shown.mode != mode
    SpectrogramPlot(
        shown?.spectrum,
        shown?.range ?: range,
        (shown?.mode ?: mode).takeUnless { pcm },
        true,
        "Frozen spectrogram",
        when {
            pending && shown?.spectrum != null -> "Updating…"
            pending -> "Reading interval…"
            else -> shown?.message
        },
    )
    Text("Position · %.3f s of %.3f s".format(Locale.US, range.startMs / 1000, bounds.endMs / 1000))
    val travel = bounds.widthMs - range.widthMs
    if (travel > 0.001)
        Slider(
            value = ((range.startMs - bounds.startMs) / travel).toFloat().coerceIn(0f, 1f),
            onValueChange = {
                select(range.move(bounds.startMs + it * travel - range.startMs, bounds))
            },
        )
    FlowRow {
        TextButton(
            enabled = range.startMs > bounds.startMs,
            onClick = { select(range.move(-range.widthMs, bounds)) },
        ) {
            Text("Earlier")
        }
        TextButton(
            enabled = range.endMs < bounds.endMs,
            onClick = { select(range.move(range.widthMs, bounds)) },
        ) {
            Text("Later")
        }
        for ((factor, label) in listOf(.5 to "Zoom in", 2.0 to "Zoom out")) {
            val w =
                (range.widthMs * factor).coerceIn(
                    min(25.0, bounds.widthMs),
                    min(2500.0, bounds.widthMs),
                )
            TextButton(
                enabled = abs(w - range.widthMs) > .01,
                onClick = {
                    val mid = (range.startMs + range.endMs) / 2
                    select(SignalTimeRange(mid - w / 2, mid + w / 2))
                },
            ) {
                Text(label)
            }
        }
    }
}
