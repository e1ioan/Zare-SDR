package dev.carpathian.sdr

import dev.carpathian.sdr.core.BandShortcut
import dev.carpathian.sdr.core.CenteredTuning
import dev.carpathian.sdr.core.KnownBands
import dev.carpathian.sdr.core.TuningGrid

/** Full-span context no longer makes the cropped linear viewport a replay tuning constraint. */
internal fun tuningFits(
    state: RadioState,
    offset: Long,
    zoom: Float,
    focusContext: Boolean,
): Boolean =
    if (state.replay || state.simulated) {
        if (focusContext)
            kotlin.math.abs(offset) + state.receiver.bandwidthHz / 2 <=
                state.usableBandwidthHz / 2 &&
                kotlin.math.abs(offset) <= state.usableBandwidthHz / 2 - 125000
        else CenteredTuning.fits(offset, state.config.sampleRate, zoom)
    } else kotlin.math.abs(offset) + state.receiver.bandwidthHz / 2 <= state.config.sampleRate * 0.4

/** Survives recomposition; it contains no Activity, service, source or UI handle. */
internal class TuningGestureMemory {
    var group = 0L
    var accumulatedHz = 0.0
    var lastHapticMs = 0L

    fun begin() {
        group++
        accumulatedHz = 0.0
    }
}

internal data class TuningGestureSnapshot(
    val radio: RadioState,
    val zoom: Float,
    val fine: Boolean,
    val step: Long,
    val desiredHz: Long,
    val busy: Boolean,
    val pcm: Boolean,
    val peakSnap: Boolean,
    val snapTaps: Boolean,
    val band: BandShortcut? = null,
    val focusContext: Boolean = false,
)

internal class TuningGestureActions(
    private val memory: TuningGestureMemory,
    private val snapshot: () -> TuningGestureSnapshot,
    private val setZoom: (Float) -> Unit,
    private val checkpoint: (Long) -> Unit,
    private val select: (Long, Boolean) -> Unit,
    private val haptic: () -> Unit,
    private val now: () -> Long,
) {
    fun begin() = memory.begin()

    fun transform(factor: Float, pan: Float) {
        val input = snapshot()
        val state = input.radio
        if (state.tuningLocked || input.busy || input.pcm) return
        var zoom = (input.zoom * factor).coerceIn(1f, 16f)
        if (!input.focusContext && (state.replay || state.simulated))
            zoom = CenteredTuning.fitZoom(zoom, state.channelOffsetHz, state.config.sampleRate)
        setZoom(zoom)
        if (pan != 0f && factor == 1f && state.running) {
            checkpoint(memory.group)
            memory.accumulatedHz +=
                -pan.toDouble() * state.config.sampleRate / zoom * (if (input.fine) 0.05 else 1.0)
            val unit = if (input.fine) 1L else input.step
            val steps = (memory.accumulatedHz / unit).toLong()
            if (steps != 0L) {
                memory.accumulatedHz -= steps * unit
                val target =
                    if (input.fine) input.desiredHz + steps
                    else
                        TuningGrid.stepped(
                            input.desiredHz,
                            steps,
                            input.step,
                            state.receiver.mode,
                            state.tuningRangeHz,
                            KnownBands.match(
                                KnownBands.shortcuts,
                                input.desiredHz,
                                state.receiver.mode,
                                input.band?.id,
                            ),
                        )
                select(target, false)
                val time = now()
                if (!input.fine && time - memory.lastHapticMs >= 50) {
                    memory.lastHapticMs = time
                    haptic()
                }
            }
        }
    }

    fun tuneOffset(offset: Int) {
        tuneOffset(offset, flank = false, measuredPeak = false)
    }

    /**
     * A measured flank peak is already resolved against the original frame. Do not move it
     * again with the old double-tap strongest-bin or step-grid selection. Plain flank taps
     * still honor the separate graph-step setting.
     */
    fun tuneFlankOffset(offset: Int, measuredPeak: Boolean) {
        tuneOffset(offset, flank = true, measuredPeak = measuredPeak)
    }

    private fun tuneOffset(offset: Int, flank: Boolean, measuredPeak: Boolean) {
        val input = snapshot()
        val state = input.radio
        if (state.tuningLocked || input.busy || input.pcm || !state.running) return
        var target = state.config.frequencyHz + offset
        if (!flank && input.peakSnap) {
            val bins = state.spectrumBins
            val candidates =
                bins.indices.filter { index ->
                    bins[index].isFinite() &&
                        kotlin.math.abs(
                            (index.toDouble() / bins.size - .5) * state.config.sampleRate - offset
                        ) <= state.receiver.bandwidthHz / 2
                }
            candidates
                .maxByOrNull { bins[it] }
                ?.let { index ->
                    target =
                        state.config.frequencyHz +
                            ((index.toDouble() / bins.size - .5) * state.config.sampleRate).toLong()
                }
        }
        val selected =
            if (input.snapTaps && !measuredPeak)
                TuningGrid.snap(
                    target,
                    input.step,
                    state.receiver.mode,
                    state.precisionTracking,
                    state.tuningRangeHz,
                    KnownBands.match(
                        KnownBands.shortcuts,
                        target,
                        state.receiver.mode,
                        input.band?.id,
                    ),
                )
            else target
        select(selected, true)
    }
}
