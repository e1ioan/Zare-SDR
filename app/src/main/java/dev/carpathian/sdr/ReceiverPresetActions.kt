package dev.carpathian.sdr

import dev.carpathian.sdr.core.RadioConfig
import dev.carpathian.sdr.core.StationPreset

/**
 * One restore transaction for decoder profiles, channels, band selection and Undo. Source and
 * playback lifetime remain with the injected existing owners.
 */
internal class ReceiverPresetActions(
    private val tune: (Long, Boolean) -> Unit,
    private val applyView: (StationPreset) -> Unit,
    private val pending: (StationPreset) -> Unit,
    private val stop: (String) -> Unit,
    private val launch: (RadioConfig) -> Unit,
) {
    fun restore(
        current: RadioState,
        preset: StationPreset,
        reason: String,
        restartCenter: Long? = null,
    ) {
        check(!current.tuningLocked) { "Radio locked. Hold to unlock." }
        if (!current.running) {
            applyView(preset)
            pending(preset)
            return
        }
        val target = current.receiverPreset(preset, restartCenter ?: preset.radio.frequencyHz)
        current.sourceCapabilities?.validate(
            target.radio.copy(frequencyHz = restartCenter ?: target.radio.frequencyHz)
        )
        val sameAcquisition =
            current.config.sampleRate == target.radio.sampleRate &&
                current.config.gainIndex == target.radio.gainIndex
        val fixedSource = current.replay || current.simulated
        require(!fixedSource || (sameAcquisition && restartCenter == null)) {
            "Recorded/test acquisition settings cannot be changed"
        }
        if (
            sameAcquisition &&
                (restartCenter == null || current.sourceCapabilities?.canRetune == true)
        ) {
            tune(restartCenter ?: target.radio.frequencyHz, !fixedSource)
            applyView(target)
        } else {
            stop(reason)
            pending(target)
            launch(
                if (restartCenter == null) target.radio
                else target.radio.copy(frequencyHz = restartCenter)
            )
        }
    }
}

internal fun decoderReconfigurationAllowed(current: RadioState, starting: Boolean, busy: Boolean) =
    !current.tuningLocked &&
        !current.audioRecording &&
        !current.audioFinalizing &&
        !current.capturing &&
        !starting &&
        !busy
