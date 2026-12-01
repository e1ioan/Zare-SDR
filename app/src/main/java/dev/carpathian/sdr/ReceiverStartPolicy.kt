package dev.carpathian.sdr

import android.content.SharedPreferences
import androidx.core.content.edit
import dev.carpathian.sdr.core.*

internal class UnavailableSourceRate(val caps: Capabilities, val request: RadioConfig) :
    IllegalArgumentException(
        "Selected rate ${formatIqRate(request.sampleRate)} unavailable at this frequency"
    ) {
    fun nearestFor(activation: DecoderActivation): Int? {
        val tuning = activation.tuning ?: return null
        return DecoderEligibility.nearest(
            activation.id,
            caps,
            tuning.signal().copy(center = request.frequencyHz, rate = request.sampleRate),
            acarsPlan(activation.acarsPlanId),
            tuning.balloonProfile,
        )
    }
}

/** Resolve only live startup intent. Recorded/test clocks and saved channel data are untouched. */
internal fun receiverStartConfig(
    capabilities: Capabilities,
    requested: RadioConfig,
    rememberedRate: Int? = null,
): RadioConfig {
    if (capabilities.kind != SourceKind.LIVE) return requested
    val rates = capabilities.sampleRatesAt(requested.frequencyHz)
    require(rates.isNotEmpty()) { "Frequency outside ${capabilities.name} supported tuning range" }
    val rate =
        listOfNotNull(requested.sampleRate, rememberedRate, RadioConfig().sampleRate).firstOrNull {
            it in rates
        } ?: rates.first()
    val gain = if (capabilities.gain == GainCapabilities.None) null else requested.gainIndex
    val resolved = requested.copy(sampleRate = rate, gainIndex = gain)
    capabilities.validate(resolved)
    return if (resolved == requested) requested else resolved
}

/**
 * Backend capability identity owns rate history; the global last rate may belong to another SDR.
 */
internal class ReceiverStartPreferences(private val prefs: SharedPreferences) {
    fun resolve(
        capabilities: Capabilities,
        requested: RadioConfig,
        exactRate: Boolean = false,
    ): RadioConfig {
        if (exactRate && requested.sampleRate !in capabilities.sampleRatesAt(requested.frequencyHz))
            throw UnavailableSourceRate(capabilities, requested)
        val remembered =
            runCatching { prefs.getInt(key(capabilities), 0).takeIf { it > 0 } }.getOrNull()
        // Explicit channel/decoder/picker actions carry this device's requested rate.
        // An ordinary Start can carry a globally restored rate from a different receiver.
        val effective =
            if (!exactRate && remembered in capabilities.sampleRatesAt(requested.frequencyHz))
                requested.copy(sampleRate = checkNotNull(remembered))
            else requested
        return receiverStartConfig(capabilities, effective, remembered)
    }

    fun remember(capabilities: Capabilities, config: RadioConfig) {
        if (
            capabilities.kind != SourceKind.LIVE ||
                config.sampleRate !in capabilities.sampleRatesAt(config.frequencyHz)
        )
            return
        if (runCatching { prefs.getInt(key(capabilities), 0) }.getOrDefault(0) == config.sampleRate)
            return
        prefs.edit { putInt(key(capabilities), config.sampleRate) }
    }

    private fun key(capabilities: Capabilities) = "rate:${capabilities.ratePreferenceId}"
}
