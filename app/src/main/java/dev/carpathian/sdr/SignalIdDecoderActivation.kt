package dev.carpathian.sdr

import dev.carpathian.sdr.core.*
import dev.carpathian.sdr.core.decoders.SstvMode
import dev.carpathian.sdr.core.signalid.SignalProof
import java.util.Locale
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

internal data class SignalIdDecoderChange(
    val reason: String?,
    val settings: ReceiverSettings,
    val frequencyHz: Long,
    val centerHz: Long,
    val offset: Int,
    val description: String,
    val balloonProfile: Int?,
    val sstvMode: SstvMode?,
)

private fun signalIdMhz(hz: Long) =
    "%.6f".format(Locale.US, hz / 1e6).trimEnd('0').trimEnd('.') + " MHz"

/** Plan against the real decoder contract, not the private Signal ID probe's channel. */
internal fun signalIdDecoderChange(
    view: IdentifyView,
    proof: SignalProof,
    st: RadioState,
    activationReason: String? = RadioService.signalId.activationReason(view),
): SignalIdDecoderChange {
    val radio = RadioService.radio
    val id = proof.decoder
    val target = proof.rfHz
    val mode =
        when (id) {
            "RDS" -> DemodMode.WFM
            "SSTV",
            "APRS",
            "DMR",
            "M17",
            "YSF",
            "DSTAR" -> DemodMode.NFM
            "ACARS" -> DemodMode.AM
            else -> st.receiver.mode
        }
    val settings =
        st.receiver.copy(
            mode = mode,
            amBandwidthHz = if (id == "ACARS") 10000 else st.receiver.amBandwidthHz,
        )
    val oldCenter = st.config.frequencyHz
    val desiredProfile =
        when {
            id != "BALLOON" -> null
            proof.name.startsWith("Wenet Classic") -> 0
            proof.name.startsWith("Wenet v2") -> 1
            proof.name.startsWith("Horus Binary") -> 2
            else -> null
        }
    val profile =
        desiredProfile?.takeIf {
            BalloonRuntime.host.state.value.profile !in setOf(BalloonMode.AUTO, it)
        }
    val sstvMode =
        if (id == "SSTV")
            SstvMode.entries
                .firstOrNull { it.recoveryName == proof.name.removePrefix("SSTV · ") }
                ?.takeIf { RadioService.decoders.state.value.mode !in setOf(SstvMode.AUTO, it) }
        else null

    // The production ISM envelope filter has a 100 kHz cutoff. When it already
    // covers the measured transmission, keep the center and listen at zero offset.
    val ismCovered =
        id == "ISM" &&
            view.card?.let { card ->
                val selectedWidth = card.plan.selectedWidth.toDouble()
                val occupied = card.features.occupiedHz?.takeIf { it.isFinite() && it > 0 }
                val width = minOf(selectedWidth, maxOf(15000.0, occupied ?: selectedWidth))
                abs(target - oldCenter) + width / 2 <= 100000
            } == true
    val planId = if (id == "ACARS") "single" else null
    val caps = st.sourceCapabilities
    fun tuning(frequency: Long, center: Long): DecoderTuning {
        val t = st.decoderTuningAt(frequency, center, settings = settings)
        return desiredProfile?.let { t.copy(balloonProfile = it) } ?: t
    }
    fun match(frequency: Long, center: Long): String? {
        val t = tuning(frequency, center)
        if (center != oldCenter && caps?.modeFor(st.config.copy(frequencyHz = center)) == null)
            return "The receiver cannot use its current sample rate at this center."
        val limit = (t.usableBandwidthHz / 2 - 125000).coerceAtLeast(0)
        if (
            abs(frequency - center) > limit &&
                (center != oldCenter || frequency - center != st.channelOffsetHz.toLong())
        )
            return "The target is outside the receiver’s tunable channel range."
        return decoderMatch(id, t, planId).reason
    }
    val initialFrequency = if (ismCovered) oldCenter else target
    var frequency = initialFrequency
    var center = oldCenter
    var reason =
        when {
            activationReason != null -> activationReason
            id !in decoderOrder -> "Not supported by Zare"
            st.tuningLocked -> "Radio locked. Hold to unlock."
            else -> match(frequency, center)
        }
    if (activationReason == null && id in decoderOrder && !st.tuningLocked && reason != null) {
        // Center-demanding consumers (ISM/RS41), the AIS dual channelizer, fixed
        // ADS-B and edge-of-span VFOs all use this same validated fallback.
        val desiredCenter = if (id == "AIS") 162_000_000L else target
        if (desiredCenter != oldCenter) {
            val recenterReason = match(target, desiredCenter)
            if (recenterReason == null) {
                reason =
                    when {
                        st.replay ||
                            st.simulated ||
                            caps?.kind != SourceKind.LIVE ||
                            caps?.canRetune != true ->
                            "This IQ source has a fixed RF center. A live receiver must be centered on the signal."
                        st.capturing || st.audioRecording || st.audioFinalizing ->
                            "Finish recording before retuning the receiver for this decoder."
                        else -> null
                    }
                if (reason == null) {
                    center = desiredCenter
                    frequency = target
                }
            } else if (!st.replay && !st.simulated && caps?.canRetune == true) {
                // If IQ bandwidth/rate truly cannot admit the production decoder,
                // keep the result honest; do not restart acquisition behind the user.
                reason = recenterReason
                val t = tuning(target, desiredCenter)
                val rate =
                    DecoderEligibility.nearest(
                        id,
                        caps,
                        t.signal(),
                        acarsPlan(planId),
                        t.balloonProfile,
                    )
                if (rate != null && rate != st.config.sampleRate)
                    reason = "$recenterReason Select ${formatIqRate(rate)} and identify again."
            }
        } else if (!st.replay && !st.simulated && caps != null) {
            val t = tuning(target, desiredCenter)
            val rate =
                DecoderEligibility.nearest(
                    id,
                    caps,
                    t.signal(),
                    acarsPlan(planId),
                    t.balloonProfile,
                )
            if (rate != null && rate != st.config.sampleRate)
                reason = "$reason Select ${formatIqRate(rate)} and identify again."
        }
    }
    val offset = (frequency - center).toInt()
    val effects = buildList {
        if (center != oldCenter) add("Retune the receiver center to " + signalIdMhz(center))
        if (
            (center != oldCenter && offset != 0) ||
                (center == oldCenter && st.channelOffsetHz != offset)
        )
            add("Tune the listening channel to " + signalIdMhz(frequency))
        if (mode != st.receiver.mode) add("Switch demodulation to " + mode.name)
        if (settings.amBandwidthHz != st.receiver.amBandwidthHz) add("Use 10 kHz AM bandwidth")
        if (id == "ACARS" && radio.acars.planId != "single") add("Select single-channel ACARS")
        val active = RadioService.selection.active.value
        if (active != null && active != id) add("Stop " + decoderLabel(active))
        if (
            (id == "DMR" ||
                center != oldCenter ||
                st.channelOffsetHz != offset ||
                st.receiver != settings) && st.audioRecording
        )
            add("End the channel audio recording")
        profile?.let { add("Select " + BalloonMode.label(it)) }
        sstvMode?.let { add("Select " + it.label) }
        add(if (id == "ISM") "Open ISM decoder for " + proof.name else "Open " + proof.name)
    }
    return SignalIdDecoderChange(
        reason,
        settings,
        frequency,
        center,
        offset,
        effects.joinToString(". ") + ".",
        profile,
        sstvMode,
    )
}

/** After a retune, the displayed RF center alone is NOT proof that the pool sees new IQ. */
internal fun signalIdRetuneReady(
    st: RadioState,
    action: SignalIdDecoderChange,
    requestedCenter: Long,
    requestedGain: Boolean,
    hardwareCenter: Long,
    generation: Long,
    settings: Wp1Stream.Settings?,
    settled: Boolean,
) =
    requestedCenter == 0L &&
        !requestedGain &&
        settled &&
        hardwareCenter == action.centerHz &&
        st.config.frequencyHz == action.centerHz &&
        st.channelOffsetHz == 0 &&
        st.receiver == action.settings &&
        settings?.let {
            it.center == action.centerHz &&
                it.offset == 0 &&
                it.receiver == action.settings &&
                it.generation.toLong() == generation
        } == true

/**
 * One explicit, cancellable Open decoder action. Revalidate the original observation once before
 * commanding the receiver, then fence the intentional retune to the same source, command revision
 * and new pool generation. Never authorize a later, unrelated retune.
 */
internal suspend fun activateSignalIdDecoder(
    view: IdentifyView,
    proof: SignalProof,
    action: SignalIdDecoderChange,
): String? {
    val radio = RadioService.radio
    val owner = RadioService.signalId
    val selection = RadioService.selection
    try {
        val retune: Boolean
        val session: ReceiverSession
        val command: Long
        val tuningRevision: Long
        val active: String?
        synchronized(radio) {
            val st = radio.state.value
            val now = signalIdDecoderChange(view, proof, st)
            if (now.reason != null || now != action)
                return now.reason ?: "Receiver settings changed. Review the action again."
            session = radio.session ?: return "IQ reception stopped."
            retune = action.centerHz != st.config.frequencyHz
            if (st.receiver != action.settings) radio.setReceiver(action.settings)
            if (retune) {
                radio.selectFrequency(action.centerHz, forceCenter = true)
                if (session.requestedCenter.get() != action.centerHz)
                    return "The receiver did not accept the center frequency."
            }
            command = radio.channelCommandRevision.get()
            tuningRevision = session.targetTuningRevision.get()
            active = selection.active.value
        }
        fun issue(st: RadioState): String? =
            when {
                owner.state.value?.token != view.token || owner.state.value?.card !== view.card ->
                    "The selected observation changed."
                radio.session !== session ||
                    !session.alive.get() ||
                    !st.running ||
                    st.sourceId != session.id ||
                    st.config.sampleRate != view.card?.plan?.rate -> "IQ source changed or stopped."
                st.tuningLocked -> "Radio locked. Hold to unlock."
                radio.channelCommandRevision.get() != command ||
                    session.targetTuningRevision.get() != tuningRevision ||
                    selection.active.value != active -> "Receiver or decoder selection changed."
                retune && (st.capturing || st.audioRecording || st.audioFinalizing) ->
                    "Recording started while tuning."
                else -> null
            }
        if (retune) {
            val result =
                withTimeoutOrNull(12000) {
                    while (true) {
                        val ready =
                            synchronized(radio) {
                                val st = radio.state.value
                                val why = issue(st)
                                if (why != null) return@withTimeoutOrNull why
                                signalIdRetuneReady(
                                    st,
                                    action,
                                    session.requestedCenter.get(),
                                    session.requestedGain.get() != null,
                                    session.centerHz.get(),
                                    session.displayEpoch.get(),
                                    session.wp1.settings,
                                    System.nanoTime() >= session.settleUntil,
                                )
                            }
                        if (ready) return@withTimeoutOrNull ""
                        delay(50)
                    }
                    @Suppress("UNREACHABLE_CODE") ""
                } ?: return "Timed out waiting for the receiver to retune and deliver new IQ."
            if (result.isNotEmpty()) return result
        }
        return synchronized(radio) {
            val st = radio.state.value
            issue(st)?.let {
                return@synchronized it
            }
            if (st.config.frequencyHz != action.centerHz)
                return@synchronized "The receiver did not reach the required center."
            if (st.channelOffsetHz != action.offset) radio.tuneChannel(action.offset)
            if (proof.decoder == "ACARS") radio.acars.choosePreset("single")
            action.balloonProfile?.let(BalloonRuntime.host::profile)
            action.sstvMode?.let(RadioService.decoders::selectMode)
            val actual = radio.state.value.decoderTuning()
            val why =
                decoderMatch(
                        proof.decoder,
                        actual,
                        if (proof.decoder == "ACARS") "single" else null,
                    )
                    .reason
            if (
                why != null ||
                    actual.frequencyHz != action.frequencyHz ||
                    actual.centerHz != action.centerHz
            )
                return@synchronized why ?: "The receiver did not reach the selected channel."
            selection.setEnabled(proof.decoder, true, actual)
            selection.unavailableReason.value
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (e: Exception) {
        return e.message ?: "Cannot open the decoder."
    }
}
