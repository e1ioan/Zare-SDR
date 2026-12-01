package dev.carpathian.sdr

import dev.carpathian.sdr.core.*

/** Existing read-only snapshot, extracted from Activity. */
internal fun currentReceiverPreset(
    state: RadioState,
    hz: Long,
    rate: Int,
    manual: Boolean,
    gain: String,
    zoom: Float,
    floor: Float,
    smoothing: Boolean,
    step: Long,
) =
    StationPreset(
        "current",
        "Current",
        RadioConfig(
            hz,
            if (state.usesCu8Controls) state.config.sampleRate else rate,
            if (state.usesCu8Controls) state.config.gainIndex
            else if (manual) gain.toInt() else null,
        ),
        state.receiver,
        state.volume,
        state.muted,
        zoom,
        floor,
        smoothing,
        step,
        state.tuningLocked,
    )
