package dev.carpathian.sdr

import dev.carpathian.sdr.core.BandShortcut
import dev.carpathian.sdr.core.Capabilities

/**
 * A band remembers listening settings across receivers. A manual crossing keeps its tuned
 * frequency.
 */
internal fun BandShortcut.tuningSession(
    current: SavedRadioSession,
    memory: SavedRadioSession?,
    liveCapabilities: Capabilities?,
    manualFrequencyHz: Long? = null,
): SavedRadioSession {
    val saved =
        memory?.takeIf {
            manualFrequencyHz != null ||
                liveCapabilities == null ||
                liveCapabilities.sampleRatesAt(it.preset.radio.frequencyHz).isNotEmpty()
        }
            ?: SavedRadioSession(
                current.preset.copy(
                    radio = current.preset.radio.copy(frequencyHz = entryHz),
                    receiver = receiver,
                    zoom = 1f,
                    step = stepHz,
                    locked = false,
                ),
                current.autoLevel,
                current.range,
                current.snap,
            )
    val preset = saved.preset
    val requested = preset.radio.copy(frequencyHz = manualFrequencyHz ?: preset.radio.frequencyHz)
    val radio =
        if (liveCapabilities == null) requested
        else {
            val gain =
                try {
                    liveCapabilities.gain.validate(requested.gainIndex)
                    requested.gainIndex
                } catch (_: IllegalArgumentException) {
                    current.preset.radio.gainIndex
                }
            receiverStartConfig(
                liveCapabilities,
                requested.copy(gainIndex = gain),
                current.preset.radio.sampleRate,
            )
        }
    return saved.copy(preset = preset.copy(radio = radio))
}
