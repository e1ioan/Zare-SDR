package dev.carpathian.sdr

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.unit.dp
import dev.carpathian.sdr.core.signalid.*
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun EnvelopeDisplayControls(
    linear: Boolean,
    setLinear: (Boolean) -> Unit,
    robust: Boolean,
    setRobust: (Boolean) -> Unit,
) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        FilterChip(
            selected = linear,
            onClick = { setLinear(!linear) },
            label = { Text(if (linear) "Linear power" else "dB power") },
        )
        FilterChip(
            selected = robust,
            onClick = { setRobust(!robust) },
            label = { Text(if (robust) "Robust scale" else "Full scale") },
        )
    }
}

@Composable
internal fun FrozenSignalViews(
    iq: FrozenSignalIq,
    range: SignalTimeRange,
    fskLike: Boolean,
    manualSpectrogram: SpectrogramView?,
    setSpectrogram: (SpectrogramView?) -> Unit,
    maximized: Boolean = false,
) {
    // Debounce gesture updates, calculate from the frozen snapshot off the UI thread, and
    // never publish a result from a different selection or a retired observation.
    val result by
        produceState<Triple<FrozenSignalIq, SignalTimeRange, FrozenSignalDetail>?>(
            null,
            iq,
            range,
        ) {
            value = null
            delay(75)
            val detail = withContext(Dispatchers.Default) { iq.inspect(range, false) }
            value = Triple(iq, range, detail)
        }
    val detail = result?.takeIf { it.first === iq && it.second == range }?.third
    if (detail == null) {
        Text("Updating frequency analysis…", style = MaterialTheme.typography.labelSmall)
    } else {
        detail.frequency?.let {
            Plot(
                "Instantaneous frequency offset · 5-sample average",
                it,
                timeRange = range,
                plotHeight = if (maximized) 160.dp else 84.dp,
            )
        } ?: Text("No frequency samples above the noise mask.")
        detail.histogram?.let { FrequencyDistribution(it, maximized) }
        detail.amplitudeVariation?.let {
            Text(
                "Envelope variation σ/μ %.3f%s"
                    .format(
                        Locale.US,
                        it,
                        if (it < .1) " · nearly constant over selection" else "",
                    ),
                style = MaterialTheme.typography.labelSmall,
            )
        }
    }
    val mode = manualSpectrogram ?: detail?.let { defaultSpectrogramView(it, fskLike) }
    SpectrogramControls(mode, manualSpectrogram, setSpectrogram)
    val spectrum by
        produceState<SpectrogramResult?>(null, iq, range, mode) {
            value = null
            if (mode != null) {
                delay(75)
                val s = withContext(Dispatchers.Default) { iq.spectrogram(range, mode) }
                value = SpectrogramResult(iq, range, mode, s)
            }
        }
    val current = spectrum?.takeIf { it.iq === iq && it.range == range && it.mode == mode }
    when {
        current == null ->
            Text("Updating spectrogram…", style = MaterialTheme.typography.labelSmall)
        current.spectrum == null ->
            Text(
                if (current.mode == SpectrogramView.RF)
                    "Select a longer interval for the spectrogram."
                else "Select at least 16 ms of measured IQ for the audio spectrogram."
            )
        else -> SpectrogramPlot(current.spectrum, range, current.mode, maximized)
    }
}

private data class SpectrogramResult(
    val iq: FrozenSignalIq,
    val range: SignalTimeRange,
    val mode: SpectrogramView,
    val spectrum: BurstSpectrogram?,
)

internal fun SpectrogramView.label() =
    when (this) {
        SpectrogramView.RF -> "RF"
        SpectrogramView.FM_AUDIO -> "FM audio"
        SpectrogramView.AM_AUDIO -> "AM audio"
    }

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SpectrogramControls(
    mode: SpectrogramView?,
    manualSpectrogram: SpectrogramView?,
    setSpectrogram: (SpectrogramView?) -> Unit,
) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        for (view in SpectrogramView.entries) {
            FilterChip(
                selected = view == mode,
                onClick = { setSpectrogram(view) },
                label = {
                    Text(
                        view.label() +
                            if (view == mode && manualSpectrogram == null) " (auto)" else ""
                    )
                },
            )
        }
        TextButton(enabled = manualSpectrogram != null, onClick = { setSpectrogram(null) }) {
            Text("Auto")
        }
    }
}

@Composable
private fun FrequencyDistribution(h: FrequencyHistogram, maximized: Boolean) {
    val color = MaterialTheme.colorScheme.primary
    val peak = h.counts.maxOrNull()?.coerceAtLeast(1) ?: 1
    Text("Frequency distribution", style = MaterialTheme.typography.labelLarge)
    Canvas(Modifier.fillMaxWidth().height(if (maximized) 104.dp else 72.dp)) {
        val w = size.width / h.counts.size
        h.counts.forEachIndexed { index, count ->
            val height = size.height * count / peak
            drawRect(color, Offset(index * w, size.height - height), Size(w, height))
        }
    }
    Text(
        "%+.2f to %+.2f kHz · relative counts"
            .format(Locale.US, h.firstHz / 1000, (h.firstHz + h.counts.size * h.stepHz) / 1000),
        style = MaterialTheme.typography.labelSmall,
    )
}
