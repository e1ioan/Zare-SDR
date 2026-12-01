package dev.carpathian.sdr

import dev.carpathian.sdr.core.*
import dev.carpathian.sdr.core.satellite.*

/** Immutable intent carried through normal device selection and USB permission; no Activity. */
internal data class SatelliteReceiverStart(
    val entry: SatelliteEntry,
    val profile: SatelliteProfile,
    val decoder: Boolean,
    val observer: Observer?,
    val manualOffsetHz: Long,
    val commandRevision: Long,
    val preparationRevision: Long = 0,
) {
    fun permitted(
        state: RadioState,
        revision: Long,
        wavActive: Boolean,
        currentPreparation: Long = preparationRevision,
    ): Boolean =
        revision == commandRevision &&
            currentPreparation == preparationRevision &&
            !state.running &&
            state.receiver == profile.receiver() &&
            satelliteStartIssue(state, wavActive, profile, decoder) == null

    fun complete(reception: SatelliteReception) =
        reception.tune(entry, profile, decoder, observer, manualOffsetHz)
}

internal fun satelliteStartIssue(
    state: RadioState,
    wavActive: Boolean,
    profile: SatelliteProfile,
    decoder: Boolean,
): String? =
    runCatching {
            check(!state.tuningLocked) { "Radio locked" }
            check(!wavActive) { "Stop WAV playback first" }
            check(!state.capturing && !state.audioRecording && !state.audioFinalizing) {
                "Finish recordings before satellite tuning"
            }
            if (decoder) check(profile.decoder != null) { "No decoder configured; use Tune" }
            profile.receiver() // Validate the saved receive mode/filter before requesting a device.
        }
        .exceptionOrNull()
        ?.message

internal fun satelliteRateIssue(
    caps: Capabilities?,
    profile: SatelliteProfile,
    rate: Int,
    decoder: Boolean,
): String? {
    val mode =
        caps?.modeFor(RadioConfig(profile.downlinkHz, rate))
            ?: return "Selected rate unavailable at the satellite downlink"
    if (!ProcessingRates.vfo(rate)) return "No compatible receiver clock"
    if (mode.usableBandwidthHz < profile.bandwidthHz)
        return "Profile does not fit current usable bandwidth"
    if (!decoder) return null
    val id = profile.decoder ?: return "No decoder configured"
    val signal =
        DecoderTuning(
            profile.downlinkHz,
            rate,
            profile.receiver().mode,
            amBandwidthHz = profile.receiver().amBandwidthHz,
            usableBandwidthHz = mode.usableBandwidthHz,
        )
    return decoderMatch(id, signal).reason
}
