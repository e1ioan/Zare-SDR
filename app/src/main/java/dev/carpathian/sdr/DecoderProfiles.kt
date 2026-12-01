package dev.carpathian.sdr

import dev.carpathian.sdr.core.*
import dev.carpathian.sdr.core.decoders.adsb.AdsbIqEngine

/** Live tuning for an explicit decoder start or preset. Browsing and replay never call this. */
internal fun decoderProfile(
    current: StationPreset,
    protocol: String,
    sondeHz: Long? = null,
    useProfileGain: Boolean = true,
): StationPreset {
    val frequency =
        when (protocol) {
            "ACARS" ->
                (sondeHz ?: current.radio.frequencyHz).also {
                    require(it in 118000000L..137000000L) {
                        "Enter an ACARS frequency between 118 and 137 MHz"
                    }
                }
            "BALLOON" ->
                (sondeHz ?: current.radio.frequencyHz).also {
                    require(it in FrequencyInput.RADIO_RANGE_HZ)
                }
            "YSF",
            "DSTAR",
            "M17",
            "DMR",
            "SSTV" -> current.radio.frequencyHz
            "RDS" ->
                current.radio.frequencyHz.also {
                    require(it in 87500000L..108000000L) {
                        "Tune an FM Broadcast station (87.5–108 MHz) first"
                    }
                }
            "ISM" ->
                (sondeHz
                        ?: current.radio.frequencyHz.takeIf {
                            dev.carpathian.sdr.core.decoders.ism.IsmIqEngine.acceptsCenter(it)
                        }
                        ?: 433920000L)
                    .also {
                        require(
                            dev.carpathian.sdr.core.decoders.ism.IsmIqEngine.acceptsCenter(it)
                        ) {
                            "Select a center in 433.05–434.79 or 863–870 MHz"
                        }
                    }
            "APRS" ->
                (sondeHz ?: current.radio.frequencyHz).also {
                    require(it in FrequencyInput.RADIO_RANGE_HZ) { "Enter a valid APRS frequency" }
                }
            "AIS" -> 162000000L
            "ADSB" -> AdsbIqEngine.CENTER_HZ
            "RS41" ->
                (sondeHz ?: current.radio.frequencyHz).also {
                    require(SondeFrequency.valid(it)) { "Enter 400.150–406.000 MHz" }
                }
            else -> error("Unknown decoder profile: $protocol")
        }
    if (protocol == "ACARS")
        return current.copy(
            radio = current.radio.copy(frequencyHz = frequency),
            receiver = ReceiverSettings(DemodMode.AM, amBandwidthHz = 10000),
            muted = true,
            step = 25000,
        )
    if (protocol in digitalVoiceDecoders)
        return current.copy(receiver = ReceiverSettings(DemodMode.NFM, nfmBandwidthHz = 12500))
    if (protocol == "BALLOON")
        return current.copy(radio = current.radio.copy(frequencyHz = frequency), muted = true)
    if (protocol == "SSTV") return current
    if (protocol == "RDS")
        return current.copy(receiver = ReceiverSettings(DemodMode.WFM), muted = false)
    return current.copy(
        radio =
            current.radio.copy(
                frequencyHz = frequency,
                gainIndex =
                    if (useProfileGain && protocol != "APRS") current.radio.gainIndex ?: 14
                    else current.radio.gainIndex,
            ),
        receiver =
            ReceiverSettings(
                DemodMode.NFM,
                nfmBandwidthHz = if (protocol == "AIS") 25000 else 12500,
            ),
        muted = if (protocol != "APRS") true else current.muted,
        zoom = 1f,
        step = if (protocol == "AIS") 25000 else 12500,
    )
}

internal fun channelRecallCenter(decoder: String?, preset: StationPreset): Long? =
    if (decoder in digitalVoiceDecoders || decoder in setOf("ADSB", "AIS", "RS41", "ISM", "ACARS"))
        preset.radio.frequencyHz
    else null
