package dev.carpathian.sdr.core

import dev.carpathian.sdr.core.decoders.acars.AcarsChannelPlan
import kotlin.math.abs

/** Acquisition metadata only. Usable bandwidth is the selected source mode's two-sided filter. */
data class DecoderSignal(
    val center: Long,
    val listening: Long,
    val rate: Int,
    val bandwidth: Int,
    val mode: DemodMode,
    val amWidth: Int = 10000,
    val audioOnly: Boolean = false,
)

enum class DecoderInput {
    IQ,
    DEMODULATED_AUDIO,
    MPX,
}

data class DecoderRequirements(
    val input: DecoderInput,
    val processingRate: Int,
    val halfBandwidth: Int,
    val ratePlan: (Int) -> Boolean,
    val mode: DemodMode? = null,
    val bands: List<LongRange> = emptyList(),
    val fixedHz: Long? = null,
    val centered: Boolean = false,
    val channelCenters: List<Long> = emptyList(),
    val acceptsAudioFile: Boolean = false,
)

data class Eligibility(val processingRate: Int?, val reason: String? = null) {
    val eligible
        get() = reason == null
}

object DecoderEligibility {
    private const val ADSB = 1_090_000_000L
    private val aviation = listOf(118_000_000L..137_000_000L)
    private val ais = listOf(161_975_000L, 162_025_000L)
    private val wk = ProcessingRates
    private val rules =
        mapOf(
            "RDS" to
                DecoderRequirements(
                    DecoderInput.MPX,
                    wk.CHANNEL,
                    100000,
                    wk::vfo,
                    DemodMode.WFM,
                    listOf(87_500_000L..108_000_000L),
                ),
            "ADSB" to
                DecoderRequirements(
                    DecoderInput.IQ,
                    wk.ADSB_MIN,
                    750000,
                    { wk.adsb(it) != null },
                    fixedHz = ADSB,
                ),
            "AIS" to
                DecoderRequirements(
                    DecoderInput.IQ,
                    32000,
                    12500,
                    wk::coarse,
                    channelCenters = ais,
                ),
            "RS41" to
                DecoderRequirements(
                    DecoderInput.IQ,
                    wk.AUDIO,
                    12000,
                    wk::coarse,
                    bands = listOf(400_150_000L..406_000_000L),
                    centered = true,
                ),
            "ISM" to
                DecoderRequirements(
                    DecoderInput.IQ,
                    wk.CHANNEL,
                    165000,
                    wk::ism,
                    bands = listOf(433_050_000L..434_790_000L, 863_000_000L..870_000_000L),
                    centered = true,
                ),
            "DSTAR" to
                DecoderRequirements(DecoderInput.IQ, 48000, 4500, wk::fourFsk, DemodMode.NFM),
            "YSF" to DecoderRequirements(DecoderInput.IQ, 48000, 6250, wk::fourFsk, DemodMode.NFM),
            "M17" to DecoderRequirements(DecoderInput.IQ, 48000, 4500, wk::m17, DemodMode.NFM),
            "DMR" to DecoderRequirements(DecoderInput.IQ, 48000, 8000, wk::coarse, DemodMode.NFM),
            "APRS" to
                DecoderRequirements(
                    DecoderInput.DEMODULATED_AUDIO,
                    wk.AUDIO,
                    6250,
                    wk::vfo,
                    DemodMode.NFM,
                    acceptsAudioFile = true,
                ),
            "SSTV" to
                DecoderRequirements(
                    DecoderInput.DEMODULATED_AUDIO,
                    wk.AUDIO,
                    4000,
                    wk::vfo,
                    acceptsAudioFile = true,
                ),
            "ACARS" to
                DecoderRequirements(
                    DecoderInput.DEMODULATED_AUDIO,
                    wk.AUDIO,
                    5000,
                    wk::vfo,
                    DemodMode.AM,
                    aviation,
                    acceptsAudioFile = true,
                ),
        )
    private val balloon =
        listOf(Triple(1152000, 210000, 127), Triple(960000, 175000, 127), Triple(48000, 8000, 1023))
            .map { (clock, half, taps) ->
                DecoderRequirements(DecoderInput.IQ, clock, half, { wk.converts(it, clock, taps) })
            }

    fun acceptsAudio(id: String) = rules[id]?.acceptsAudioFile == true

    fun match(
        id: String,
        signal: DecoderSignal,
        plan: AcarsChannelPlan? = null,
        balloonProfile: Int = 3,
    ): Eligibility {
        if (id == "BALLOON") {
            val profiles =
                if (balloonProfile == 3) balloon
                else listOfNotNull(balloon.getOrNull(balloonProfile))
            val choices = profiles.map { evaluate(it, signal) }
            return choices.firstOrNull { it.eligible }
                ?: choices.lastOrNull()
                ?: Eligibility(null, "Unknown Balloon profile")
        }
        val rule = rules[id] ?: return Eligibility(null, "Unknown decoder")
        if (id == "ACARS" && plan != null) {
            if (plan.channelsHz.any { abs(it - signal.center) < AcarsChannelPlan.DC_MARGIN_HZ })
                return Eligibility(null, "An ACARS channel falls in the center DC exclusion")
            return evaluate(
                rule.copy(
                    input = DecoderInput.IQ,
                    ratePlan = wk::acars,
                    mode = null,
                    halfBandwidth = AcarsChannelPlan.EDGE_MARGIN_HZ.toInt(),
                    channelCenters = plan.channelsHz + signal.listening,
                    acceptsAudioFile = false,
                ),
                signal,
            )
        }
        if (!signal.audioOnly && id == "ACARS" && signal.amWidth != 10000)
            return Eligibility(null, "Single-channel ACARS needs 10 kHz AM")
        if (
            !signal.audioOnly &&
                id == "AIS" &&
                (signal.center !in 161_990_000L..162_010_000L ||
                    signal.listening !in ais.first()..ais.last())
        )
            return Eligibility(null, "AIS A and B must fit the 128 kS/s channelizer around 162 MHz")
        val activeRule =
            if (id == "SSTV" && !signal.audioOnly)
                rule.copy(
                    halfBandwidth =
                        when (signal.mode) {
                            DemodMode.WFM -> 100000
                            DemodMode.NFM -> 6250
                            DemodMode.AM -> maxOf(rule.halfBandwidth, signal.amWidth / 2)
                            else -> rule.halfBandwidth
                        }
                )
            else rule
        val match = evaluate(activeRule, signal)
        return if (id == "ADSB" && match.eligible) Eligibility(wk.adsb(signal.rate)) else match
    }

    private fun evaluate(rule: DecoderRequirements, s: DecoderSignal): Eligibility {
        fun fail(reason: String) = Eligibility(null, reason)
        if (s.audioOnly)
            return when {
                !rule.acceptsAudioFile -> fail("Needs recorded IQ")
                s.rate !in 8000..96000 -> fail("Unsupported recording audio clock")
                else -> Eligibility(rule.processingRate)
            }
        if (s.rate <= 0 || s.bandwidth <= 0) return fail("Source has no usable IQ bandwidth")
        if (rule.mode != null && rule.mode != s.mode)
            return fail("Needs ${rule.mode.name} demodulation")
        if (rule.bands.isNotEmpty() && rule.bands.none { s.listening in it })
            return fail("Listening frequency outside decoder band")
        if (rule.centered && s.listening != s.center)
            return fail("Center the source on the listening frequency")
        val half = minOf(s.rate, s.bandwidth) / 2L
        if (rule.fixedHz == ADSB && s.rate < wk.ADSB_MIN && abs(ADSB - s.center) <= half)
            return fail("Needs ≥ 2 MS/s")
        val stations = rule.channelCenters.ifEmpty { listOf(rule.fixedHz ?: s.listening) }
        if (stations.any { abs(it - s.center) > half - rule.halfBandwidth })
            return fail(
                if (rule.fixedHz != null) "1090 MHz outside usable span"
                else "Channel and filter do not fit the usable span"
            )
        if (!rule.ratePlan(s.rate)) {
            if (rule.fixedHz == ADSB && s.rate < wk.ADSB_MIN) return fail("Needs ≥ 2 MS/s")
            return fail("No supported conversion from ${formatIqRate(s.rate)} to the decoder clock")
        }
        return Eligibility(rule.processingRate)
    }

    fun rates(
        id: String,
        caps: Capabilities,
        signal: DecoderSignal,
        plan: AcarsChannelPlan? = null,
        profile: Int = 3,
    ): List<Int> =
        caps.sampleRatesAt(signal.center).filter { rate ->
            val mode = caps.modeFor(RadioConfig(signal.center, rate)) ?: return@filter false
            match(id, signal.copy(rate = rate, bandwidth = mode.usableBandwidthHz), plan, profile)
                .eligible
        }

    fun nearest(
        id: String,
        caps: Capabilities,
        signal: DecoderSignal,
        plan: AcarsChannelPlan? = null,
        profile: Int = 3,
    ): Int? = rates(id, caps, signal, plan, profile).minByOrNull { abs(it.toLong() - signal.rate) }
}
