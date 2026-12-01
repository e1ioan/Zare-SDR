package dev.carpathian.sdr

import dev.carpathian.sdr.core.*

data class DecoderTuning(
    val frequencyHz: Long,
    val sampleRate: Int,
    val mode: DemodMode,
    val centerHz: Long = frequencyHz,
    val amBandwidthHz: Int = 10000,
    val format: SampleFormat = SampleFormat.CU8,
    val pooledIq: Boolean = false,
    val usableBandwidthHz: Int = sampleRate,
    val balloonProfile: Int = BalloonMode.AUTO,
)

data class DecoderActivation(
    val id: String,
    val tuning: DecoderTuning? = null,
    val pcm: Boolean = false,
    val pendingSource: Boolean = false,
    val acarsPlanId: String? = null,
    val voiceOptions: dev.carpathian.sdr.core.decoders.voice.VoiceOptions? = null,
)

internal fun StationPreset.decoderTuning(center: Long = radio.frequencyHz) =
    DecoderTuning(
        radio.frequencyHz,
        radio.sampleRate,
        receiver.mode,
        center,
        receiver.amBandwidthHz,
        balloonProfile = BalloonRuntime.host.state.value.profile,
    )

/** The preset editor has no IQ format or usable bandwidth; only use it while stopped. */
internal inline fun RadioState.activeOrDraftDecoderTuning(draft: () -> DecoderTuning) =
    if (running) decoderTuning() else draft()

internal fun RadioState.decoderTuning() =
    decoderTuningAt(config.frequencyHz + channelOffsetHz, config.frequencyHz)

internal fun RadioState.decoderTuningAt(
    frequencyHz: Long,
    centerHz: Long,
    rate: Int = config.sampleRate,
    settings: ReceiverSettings = receiver,
) =
    DecoderTuning(
        frequencyHz,
        rate,
        settings.mode,
        centerHz,
        settings.amBandwidthHz,
        iqFormat,
        pooledIq,
        minOf(
            rate,
            sourceCapabilities?.modeFor(RadioConfig(centerHz, rate))?.usableBandwidthHz ?: rate,
        ),
        BalloonRuntime.host.state.value.profile,
    )

internal fun RadioState.receiverPreset(
    preset: StationPreset,
    centerHz: Long = preset.radio.frequencyHz,
    protocol: String? = null,
    acarsPlan: String? = null,
): StationPreset {
    val caps = sourceCapabilities ?: return preset
    if (!running) return preset
    require(preset.radio.sampleRate in caps.sampleRatesAt(centerHz)) {
        "Saved IQ rate ${formatIqRate(preset.radio.sampleRate)} is unavailable at this frequency"
    }
    val gain = if (caps.gain is GainCapabilities.Indexed) preset.radio.gainIndex else null
    return preset.copy(radio = preset.radio.copy(gainIndex = gain))
}

internal fun DecoderTuning.signal() =
    DecoderSignal(centerHz, frequencyHz, sampleRate, usableBandwidthHz, mode, amBandwidthHz)

internal fun acarsPlan(id: String?) =
    dev.carpathian.sdr.core.decoders.acars.AviationPresets.acars
        .firstOrNull { it.id == id }
        ?.acarsPlan()

internal fun decoderMatch(id: String, t: DecoderTuning, acarsPlanId: String? = null): Eligibility =
    if (
        id == "ACARS" &&
            acarsPlanId != null &&
            acarsPlanId != "single" &&
            acarsPlan(acarsPlanId) == null
    )
        Eligibility(null, "Unknown ACARS channel plan")
    else DecoderEligibility.match(id, t.signal(), acarsPlan(acarsPlanId), t.balloonProfile)

internal fun decoderSupports(id: String, t: DecoderTuning, acarsPlanId: String? = null) =
    decoderMatch(id, t, acarsPlanId).eligible

internal fun adsbSupports(rate: Int, format: SampleFormat, centerHz: Long, listeningHz: Long) =
    decoderSupports("ADSB", DecoderTuning(listeningHz, rate, DemodMode.NFM, centerHz))
