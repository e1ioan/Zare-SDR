package dev.carpathian.sdr

import dev.carpathian.sdr.core.*
import dev.carpathian.sdr.core.decoders.acars.AviationPresets

/** Existing owners implement effects; this workflow owns no service, player or UI lifecycle. */
internal interface DecoderActionHost {
    val state: RadioState
    val capabilities: Capabilities?
        get() = state.sourceCapabilities

    fun offerRate(message: String, rate: Int?, centerHz: Long, apply: () -> Unit) {
        error(message)
    }

    val wavSampleRate: Int
        get() = ProcessingRates.AUDIO

    val wavActive: Boolean
    val recordingOnly: Boolean
        get() = false

    val busy: Boolean

    fun currentPreset(): StationPreset

    fun remember()

    fun markRestore(p: StationPreset)

    fun prepare(p: StationPreset, clearChannel: Boolean, clearPending: Boolean)

    fun restore(current: RadioState, p: StationPreset, reason: String)

    fun chooseAcars(id: String)

    fun stop(reason: String)

    fun applyView(p: StationPreset)

    fun pending(p: StationPreset)

    fun tuneAcarsChannel(offsetHz: Int)

    fun launchAtOffset(config: RadioConfig, offset: Int) = launch(config)

    fun launch(config: RadioConfig)

    fun rememberSonde(hz: Long)

    fun select(protocol: String, enabled: Boolean, tuning: DecoderTuning? = null)

    fun pendingDecoder(protocol: String, tuning: DecoderTuning, reason: String) =
        select(protocol, true, tuning)

    fun pcmStarted()

    fun showSstv()

    fun error(message: String)
}

internal class DecoderActions(private val host: DecoderActionHost) {
    private fun recordingUnavailable(): Boolean {
        if (!host.recordingOnly || host.wavActive || (host.state.running && host.state.replay))
            return false
        host.error("Open the recording from Library to decode it again.")
        return true
    }

    private fun resolve(
        protocol: String,
        tuning: DecoderTuning,
        plan: String?,
        apply: (Int) -> Unit,
    ): Boolean {
        val caps = host.capabilities
        val mode = caps?.modeFor(RadioConfig(tuning.centerHz, tuning.sampleRate))
        val t = tuning.copy(usableBandwidthHz = mode?.usableBandwidthHz ?: tuning.usableBandwidthHz)
        val result = decoderMatch(protocol, t, plan)
        val reason =
            if (caps != null && mode == null) "Selected rate unavailable at this center"
            else result.reason
        if (reason == null) return true
        if (protocol == "ACARS" && plan != null) host.chooseAcars(plan)
        host.pendingDecoder(protocol, t, reason)
        val nearest =
            caps
                ?.takeIf { it.kind == SourceKind.LIVE }
                ?.let {
                    DecoderEligibility.nearest(
                        protocol,
                        it,
                        t.signal(),
                        acarsPlan(plan),
                        t.balloonProfile,
                    )
                }
        host.offerRate(reason, nearest, t.centerHz) { if (nearest != null) apply(nearest) }
        return false
    }

    fun start(
        protocol: String,
        sondeHz: Long? = null,
        enabled: Boolean = true,
        requestedRate: Int? = null,
        preferCurrentInput: Boolean = false,
    ) {
        if (host.state.tuningLocked) {
            host.error("Radio locked. Hold to unlock.")
            return
        }
        if (!enabled) {
            host.remember()
            host.select(protocol, false)
            return
        }
        if (recordingUnavailable()) return
        val current = host.state
        if (host.wavActive) {
            val tuning = current.decoderTuning()
            val eligibility =
                DecoderEligibility.match(
                    protocol,
                    tuning.signal().copy(rate = host.wavSampleRate, audioOnly = true),
                )
            if (eligibility.eligible) {
                host.select(protocol, true)
                host.pcmStarted()
                if (protocol == "SSTV") host.showSstv()
            } else {
                val reason = checkNotNull(eligibility.reason)
                host.pendingDecoder(protocol, tuning, reason)
                host.error(reason)
            }
            return
        }
        if (current.running && (current.replay || current.simulated)) {
            val tuning = current.decoderTuning()
            if (resolve(protocol, tuning, null) {}) {
                host.remember()
                host.select(protocol, true, tuning)
                if (protocol == "SSTV") host.showSstv()
            }
            return
        }
        val currentTuning = current.decoderTuning()
        if (
            current.running &&
                requestedRate == null &&
                sondeHz == null &&
                (preferCurrentInput || protocol == "ADSB" || protocol == "RDS") &&
                decoderSupports(protocol, currentTuning)
        ) {
            if (
                resolve(protocol, currentTuning, null) {
                    start(protocol, sondeHz, true, it, preferCurrentInput)
                }
            ) {
                host.remember()
                host.select(protocol, true, currentTuning)
                if (protocol == "SSTV") host.showSstv()
            }
            return
        }
        if (!decoderReconfigurationAllowed(current, false, host.busy)) {
            host.error("Stop captures/playback and unlock tuning before starting a decoder.")
            return
        }
        try {
            val before = host.currentPreset()
            val rate =
                requestedRate
                    ?: if (current.running) current.config.sampleRate else before.radio.sampleRate
            val base = before.copy(radio = before.radio.copy(sampleRate = rate))
            val profile = decoderProfile(base, protocol, sondeHz, useProfileGain = !preferCurrentInput)
            val channel = profile.radio.frequencyHz
            val currentCenter = current.config.frequencyHz
            // A VFO can display the desired frequency at the edge of an unsuitable capture.
            val canKeepCenter =
                current.running &&
                    currentTuning.frequencyHz == channel &&
                    current.sourceCapabilities?.sampleRatesAt(currentCenter)?.contains(rate) != false &&
                    decoderSupports(
                        protocol,
                        current.decoderTuningAt(channel, currentCenter, rate, profile.receiver),
                    )
            val center = if (canKeepCenter) currentCenter else channel
            val tuning = current.decoderTuningAt(channel, center, rate, profile.receiver)
            if (!resolve(protocol, tuning, null) { start(protocol, sondeHz, true, it, preferCurrentInput) }) return
            val p = current.receiverPreset(profile, center)
            host.remember()
            host.markRestore(p)
            host.prepare(
                p,
                p.radio.frequencyHz != before.radio.frequencyHz ||
                    p.receiver.mode != before.receiver.mode,
                true,
            )
            if (canKeepCenter && p.radio.copy(frequencyHz = center) == current.config) {
                host.applyView(p)
            } else if (canKeepCenter && center != channel) {
                host.stop("Changing decoder acquisition settings")
                host.pending(p)
                host.applyView(p)
                host.launchAtOffset(
                    p.radio.copy(frequencyHz = center),
                    (p.radio.frequencyHz - center).toInt(),
                )
            } else host.restore(current, p, "Selecting decoder profile")
            if (protocol == "RS41") host.rememberSonde(p.radio.frequencyHz)
            host.select(protocol, true, tuning)
            if (protocol == "SSTV") host.showSstv()
            if (!current.running) host.launch(p.radio)
        } catch (e: Exception) {
            host.error(e.message ?: "Cannot start decoder")
        }
    }

    fun startAcars(planId: String, requestedRate: Int? = null) {
        if (host.state.tuningLocked) {
            host.error("Radio locked. Hold to unlock.")
            return
        }
        if (recordingUnavailable()) return
        if (planId.startsWith("single:")) {
            val current = host.state
            if (
                !host.wavActive &&
                    !current.replay &&
                    !decoderReconfigurationAllowed(current, false, host.busy)
            ) {
                host.error("Unlock tuning and stop captures first.")
                return
            }
            host.remember()
            host.chooseAcars("single")
            start("ACARS", planId.substringAfter(':').toLong())
            return
        }
        val plan = AviationPresets.acars.first { it.id == planId }
        val current = host.state
        if (host.wavActive) {
            start("ACARS")
            return
        }
        if (current.running && (current.replay || current.simulated)) {
            if (!resolve("ACARS", current.decoderTuning(), plan.id) {}) return
            host.remember()
            host.chooseAcars(planId)
            host.select("ACARS", true, current.decoderTuning())
            return
        }
        if (!decoderReconfigurationAllowed(current, false, host.busy)) {
            host.error("Unlock tuning and stop captures before selecting an ACARS preset.")
            return
        }
        try {
            val suggested =
                decoderProfile(host.currentPreset(), "ACARS", plan.channelsHz.first()).let {
                    it.copy(
                        radio =
                            it.radio.copy(
                                sampleRate =
                                    requestedRate
                                        ?: if (current.running) current.config.sampleRate
                                        else it.radio.sampleRate
                            )
                    )
                }
            val tuning =
                current.decoderTuningAt(
                    suggested.radio.frequencyHz,
                    plan.centerHz,
                    suggested.radio.sampleRate,
                    suggested.receiver,
                )
            if (!resolve("ACARS", tuning, planId) { startAcars(planId, it) }) return
            val p = current.receiverPreset(suggested, plan.centerHz, "ACARS", planId)
            val capture = p.radio.copy(frequencyHz = plan.centerHz)
            host.remember()
            val reuse =
                current.running &&
                    current.receiver.mode == DemodMode.AM &&
                    current.config == capture
            host.markRestore(p)
            if (current.running && !reuse) host.stop("Selecting ACARS preset")
            host.chooseAcars(planId)
            host.prepare(p, true, clearPending = reuse)
            if (reuse) host.tuneAcarsChannel((p.radio.frequencyHz - capture.frequencyHz).toInt())
            host.applyView(p)
            if (!reuse) host.pending(p)
            host.select("ACARS", true, tuning)
            if (!reuse) host.launch(capture)
        } catch (e: Exception) {
            host.error(e.message ?: "Cannot start ACARS")
        }
    }
}
