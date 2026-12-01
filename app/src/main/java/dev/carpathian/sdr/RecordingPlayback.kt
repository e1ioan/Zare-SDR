package dev.carpathian.sdr

import dev.carpathian.sdr.core.DemodMode
import dev.carpathian.sdr.core.ReceiverSettings
import dev.carpathian.sdr.core.RecordedIqSource

/** A file fixes the RF capture. "Decode with" may change the software demodulator. */
internal fun RecordedIqSource.forPlayback(
    decoder: String?,
    fallback: ReceiverSettings,
    acarsPlan: String?,
): RecordedIqSource {
    if (decoder == null) return this
    val settings = playbackSettings(decoder, fallback)
    val match = decoderMatch(decoder, playbackTuning(settings), acarsPlan)
    require(match.eligible) { "${decoderLabel(decoder)} · ${match.reason}" }
    if (settings == replayReceiver) return this
    return object : RecordedIqSource by this {
        override val replayReceiver = settings
    }
}

internal fun RecordedIqSource.playbackSettings(
    decoder: String,
    fallback: ReceiverSettings,
): ReceiverSettings {
    val saved = replayReceiver ?: fallback
    return when (decoder) {
        "DMR",
        "YSF",
        "DSTAR",
        "M17",
        "APRS" -> saved.copy(mode = DemodMode.NFM)
        "ACARS" -> saved.copy(mode = DemodMode.AM, amBandwidthHz = 10_000)
        "RDS" -> saved.copy(mode = DemodMode.WFM)
        else -> saved
    }
}

internal fun RecordedIqSource.playbackTuning(settings: ReceiverSettings): DecoderTuning {
    return DecoderTuning(
        frequencyHz = replayConfig.frequencyHz + replayOffsetHz,
        centerHz = replayConfig.frequencyHz,
        sampleRate = replayConfig.sampleRate,
        usableBandwidthHz =
            capabilities.modeFor(replayConfig)?.usableBandwidthHz ?: replayConfig.sampleRate,
        mode = settings.mode,
        amBandwidthHz = settings.amBandwidthHz,
        pooledIq = true,
        balloonProfile = BalloonRuntime.host.state.value.profile,
    )
}
