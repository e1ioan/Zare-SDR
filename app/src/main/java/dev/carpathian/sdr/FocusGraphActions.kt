package dev.carpathian.sdr

import androidx.compose.runtime.*
import dev.carpathian.sdr.core.FrequencyProjection
import dev.carpathian.sdr.core.FrequencyViewport
import dev.carpathian.sdr.core.SignalPeakFrame

/** Same projection is used by spectrum, waterfall, axis, filter and gestures. */
@Composable
internal fun rememberReceiverProjection(
    state: RadioState,
    viewport: FrequencyViewport,
    enabled: Boolean,
): FrequencyProjection {
    val center = state.config.frequencyHz
    val rate = state.config.sampleRate
    val listening = center + state.channelOffsetHz
    return remember(center, rate, viewport, enabled, listening) {
        if (enabled)
            FrequencyProjection.listeningCentered(center, rate, listening, viewport.zoom.toDouble())
        else FrequencyProjection.linear(center, rate, viewport)
    }
}

@Composable
internal fun rememberFocusGraphActions(
    state: RadioState,
    projection: FrequencyProjection,
    viewport: FrequencyViewport,
    enabled: Boolean,
    blocked: Boolean,
    onTransform: (Float, Float) -> Unit,
    inspect: (Double, Float, Float) -> Unit,
    tune: (Double) -> Unit,
    menu: ((Double) -> Unit)? = null,
    snapToSignal: Boolean = false,
    tuneFlank: ((Double, Boolean) -> Unit)? = null,
): FocusGraphActions? {
    val isBlocked by rememberUpdatedState(blocked || state.tuningLocked || !enabled)
    val sourceId by rememberUpdatedState(state.sourceId)
    val rate by rememberUpdatedState(state.config.sampleRate)
    val transform by rememberUpdatedState(onTransform)
    val zoom by rememberUpdatedState(viewport.zoom)
    if (!enabled) return null
    fun currentSource() =
        !isBlocked && sourceId == state.sourceId && rate == state.config.sampleRate
    return FocusGraphActions(
        projection,
        inspect = inspect,
        tune = { hz -> if (currentSource()) tune(hz) },
        menu = menu,
        dragHz = { delta ->
            if (currentSource() && delta.isFinite() && delta != 0.0)
                transform(1f, projectedPanFraction(delta, projection.capture.widthHz, zoom))
        },
        pinch = { factor ->
            // Zoom changes the display, never the VFO; the listening frequency stays anchored.
            if (currentSource() && factor.isFinite() && factor > 0) transform(factor, 0f)
        },
        signalSnap =
            if (snapToSignal && projection.hasFlanks)
                FlankSignalSnap(SignalPeakFrame(projection.capture, state.bins), state.tuningRangeHz)
            else null,
        tuneFlank =
            tuneFlank?.let { action ->
                { hz: Double, peak: Boolean -> if (currentSource()) action(hz, peak) }
            },
    )
}
