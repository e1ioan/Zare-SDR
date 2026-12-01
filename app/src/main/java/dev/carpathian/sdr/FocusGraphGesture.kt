package dev.carpathian.sdr

import dev.carpathian.sdr.core.FrequencyProjection
import dev.carpathian.sdr.core.PlotRegion
import dev.carpathian.sdr.core.SignalPeakFrame

internal data class FlankSignalSnap(val frame: SignalPeakFrame?, val tuningRange: LongRange)

/** Normal receiver only; the Signal ID overlay keeps its own gesture owner. */
internal data class FocusGraphActions(
    val projection: FrequencyProjection,
    val inspect: (Double, Float, Float) -> Unit,
    val tune: (Double) -> Unit,
    val menu: ((Double) -> Unit)? = null,
    val dragHz: (Double) -> Unit,
    val pinch: (Float) -> Unit,
    val signalSnap: FlankSignalSnap? = null,
    val tuneFlank: ((Double, Boolean) -> Unit)? = null,
)

/** Resolve taps and incremental drag deltas against the pointer-down RF geometry. */
internal class FocusGraphGesture(val actions: FocusGraphActions, val width: Int, x: Float) {
    val region = actions.projection.regionAt(x.toDouble() / width)

    fun hz(x: Float) = actions.projection.frequencyAtPixel(x.toDouble(), width.toDouble())

    fun deltaHz(x: Float, dx: Float): Double = hz(x + dx) - hz(x)

    fun tuneAt(x: Float) {
        val hz = hz(x)
        val capture = actions.projection.capture
        if (hz in capture.lowHz..capture.highHz) actions.tune(hz)
    }

    /** Only a confirmed single tap whose pointer started in a flank may snap. */
    fun tuneFlankAt(x: Float, radiusPx: Float) {
        val capture = actions.projection.capture
        val touched = hz(x)
        if (region == PlotRegion.FOCUS) return
        val peak =
            actions.signalSnap?.let { snap ->
                snap.frame?.nearest(actions.projection, x, width, radiusPx, snap.tuningRange)
            }
        // The current capture's blank area still cannot tune by an ordinary tap. A valid
        // historical row can, however, show an actual signal in that part of the projection.
        if (peak == null && touched !in capture.lowHz..capture.highHz) return
        val tune = actions.tuneFlank
        if (tune != null) tune(peak ?: touched, peak != null) else actions.tune(peak ?: touched)
    }
}

/** Express projected RF motion in the existing step/Fine/Undo transform's pan units. */
internal fun projectedPanFraction(deltaHz: Double, rate: Double, zoom: Float): Float =
    (-deltaHz * zoom / rate).toFloat()
