package dev.carpathian.sdr

import android.os.SystemClock
import dev.carpathian.sdr.core.*
import dev.carpathian.sdr.core.satellite.*
import java.time.Instant
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

internal data class SatelliteReceptionState(
    val armed: Boolean = false,
    val identity: String = "",
    val nominalHz: Long = 0,
    val manualOffsetHz: Long = 0,
    val deltaHz: Long = 0,
    val appliedHz: Long = 0,
    val status: String = "Doppler off",
    val catalogNumber: Int? = null,
    val profileId: String? = null,
)

/**
 * Service owns scheduling; controller monitor owns radio mutations. The independent gate serializes
 * cancellation with final tracked writes without acquiring DecoderSelection's lock.
 */
internal class SatelliteReception(
    private val radio: RadioController,
    private val selection: DecoderSelection,
) {
    private val gate = Any()
    private val guard = TrackingGuard()
    private val preparation = AtomicLong()
    internal val preparationRevision: Long
        get() = preparation.get()

    private var scope: CoroutineScope? = null
    private var job: Job? = null
    private val mutable = MutableStateFlow(SatelliteReceptionState())
    val state = mutable.asStateFlow()

    private data class Binding(
        val token: Long,
        val source: Long,
        val center: Long,
        val rate: Int,
        val receiver: ReceiverSettings,
        val decoder: String?,
    )

    @Volatile private var binding: Binding? = null

    private data class Completed(val decoder: String?, val tuning: DecoderTuning)

    @Volatile private var completed: Completed? = null

    init {
        radio.cancelSatelliteTracking = ::disarm
        selection.onExplicitChange = {
            radio.cancelChannelWork("Decoder selection changed")
            disarm("Decoder selection changed")
        }
        selection.trackedTuning = { tuning ->
            val b = binding
            (completed?.let { it.decoder == selection.active.value && it.tuning == tuning } ==
                true) ||
                (b != null &&
                    guard.current(b.token) &&
                    tuning.frequencyHz ==
                        radio.state.value.config.frequencyHz + radio.state.value.channelOffsetHz &&
                    tuning.centerHz == b.center &&
                    tuning.sampleRate == b.rate &&
                    tuning.mode == b.receiver.mode)
        }
    }

    fun attach(scope: CoroutineScope) {
        this.scope = scope
    }

    fun detach() {
        disarm("Receiver service stopped")
        scope = null
    }

    fun disarm(reason: String = "Doppler off") {
        synchronized(gate) {
            preparation.incrementAndGet()
            guard.cancel()
            binding?.let { completed = Completed(it.decoder, radio.state.value.decoderTuning()) }
            binding = null
            job?.cancel()
            job = null
            radio.continuousOffset = null
            radio.setPrecisionTracking(false)
            mutable.update { it.copy(armed = false, status = reason) }
        }
    }

    fun catalogEntryRemoved(cat: Int) {
        synchronized(radio) {
            if (mutable.value.catalogNumber != cat) return
            disarm("Satellite removed")
            radio.satelliteIdentity = null
            mutable.value = SatelliteReceptionState(status = "Satellite removed")
        }
    }

    fun tuneIssue(
        profile: SatelliteProfile,
        decoder: Boolean,
        trackingOnly: Boolean = false,
        allowStart: Boolean = false,
    ): String? {
        val s = radio.state.value
        if (!s.running && allowStart)
            return satelliteStartIssue(s, RadioService.player.state.value.active, profile, decoder)
        return runCatching {
                check(!s.tuningLocked) { "Radio locked" }
                check(s.running && radio.session?.alive?.get() == true) {
                    "Start a connected receiver first"
                }
                check(!s.replay && !s.simulated && !RadioService.player.state.value.active) {
                    "Live tuning is unavailable during replay/test/WAV"
                }
                check(trackingOnly || (!s.capturing && !s.audioRecording && !s.audioFinalizing)) {
                    "Finish recordings before satellite tuning"
                }
                val capabilities =
                    checkNotNull(s.sourceCapabilities) { "Source capabilities unavailable" }
                capabilities.validate(s.config.copy(frequencyHz = profile.downlinkHz))
                check(capabilities.canRetune) { "Source cannot retune" }
                satelliteRateIssue(capabilities, profile, s.config.sampleRate, decoder)?.let {
                    error(it)
                }
            }
            .exceptionOrNull()
            ?.message
    }

    /** UI records exactly one normal Undo snapshot before this explicit transaction. */
    fun tune(
        entry: SatelliteEntry,
        profile: SatelliteProfile,
        decoder: Boolean,
        observer: Observer? = null,
        manualOffsetHz: Long = 0,
    ) =
        synchronized(radio) {
            check(scope != null) { "Receiver service unavailable" }
            tuneIssue(profile, decoder)?.let { error(it) }
            disarm("Satellite tuning")
            selection.active.value?.let { selection.setEnabled(it, false) }
            radio.setReceiver(profile.receiver())
            radio.selectFrequency(profile.downlinkHz, forceCenter = true)
            radio.satelliteIdentity = "${entry.name} · ${profile.label}"
            val token = preparation.incrementAndGet()
            val source = radio.state.value.sourceId
            mutable.value =
                SatelliteReceptionState(
                    identity = radio.satelliteIdentity!!,
                    nominalHz = profile.downlinkHz,
                    appliedHz = profile.downlinkHz,
                    status = "Tuning; Doppler off",
                    catalogNumber = entry.catalogNumber,
                    profileId = profile.id,
                )
            scope!!.launch(Dispatchers.Default) {
                try {
                    withTimeout(15000) {
                        radio.state.first { s ->
                            preparation.get() != token ||
                                !s.running ||
                                (s.sourceId == source &&
                                    s.config.frequencyHz == profile.downlinkHz &&
                                    s.channelOffsetHz == 0 &&
                                    radio.session?.requestedCenter?.get() == 0L &&
                                    System.nanoTime() >=
                                        (radio.session?.settleUntil ?: Long.MAX_VALUE) &&
                                    radio.session?.wp1?.settings?.let {
                                        it.center == profile.downlinkHz &&
                                            it.offset == 0 &&
                                            it.receiver == profile.receiver()
                                    } == true)
                        }
                    }
                    synchronized(radio) {
                        if (
                            preparation.get() != token ||
                                !radio.state.value.running ||
                                radio.state.value.sourceId != source
                        )
                            return@synchronized
                        if (decoder)
                            selection.setEnabled(
                                profile.decoder!!,
                                true,
                                radio.state.value.decoderTuning(),
                            )
                        if (decoder && profile.decoder == "SSTV") radio.decoders.showWindow()
                        runCatching {
                                arm(
                                    entry,
                                    profile,
                                    checkNotNull(observer) { "Set observer first" },
                                    manualOffsetHz,
                                )
                            }
                            .onFailure { error ->
                                mutable.update {
                                    it.copy(
                                        status =
                                            "Tuned${if (decoder) " · ${profile.decoder} enabled" else ""} · Doppler unavailable: ${error.message}"
                                    )
                                }
                            }
                    }
                } catch (e: CancellationException) {
                    if (e is TimeoutCancellationException && preparation.get() == token)
                        mutable.update {
                            it.copy(status = "Tune did not settle; decoder not started")
                        }
                } catch (e: Exception) {
                    if (preparation.get() == token)
                        mutable.update { it.copy(status = e.message ?: "Tune failed") }
                }
            }
        }

    fun arm(
        entry: SatelliteEntry,
        profile: SatelliteProfile,
        observer: Observer,
        manualOffsetHz: Long = 0,
    ) {
        val decoder = selection.active.value
        synchronized(radio) {
            val serviceScope = checkNotNull(scope) { "Receiver service unavailable" }
            tuneIssue(profile, decoder != null, trackingOnly = true)?.let { error(it) }
            check(!radio.state.value.capturing || radio.session?.capture?.get() is SigMfCapture) {
                "Doppler requires a raw SigMF capture rather than a legacy IQ clip"
            }
            check(decoder == null || decoder == profile.decoder) {
                "Selected decoder does not match profile"
            }
            check(profile.mode != DemodMode.WFM) { "Continuous WFM tracking is not supported" }
            val elements = checkNotNull(entry.orbit) { "No orbital elements" }
            elements.tuningIssue(Instant.now())?.let { error(it) }
            check(manualOffsetHz in -25000..25000) { "Manual offset must be within ±25000 Hz" }
            val s = radio.state.value
            check(s.receiver == profile.receiver()) { "Tune this profile first" }
            check(s.config.frequencyHz == profile.downlinkHz) {
                "Tune this profile first to center its passband"
            }
            check(
                mutable.value.catalogNumber == entry.catalogNumber &&
                    mutable.value.profileId == profile.id
            ) {
                "Tune this satellite profile first"
            }
            check(radio.satelliteIdentity == "${entry.name} · ${profile.label}") {
                "Tune this satellite profile first"
            }
            val receiverSession = checkNotNull(radio.session)
            check(
                receiverSession.requestedCenter.get() == 0L &&
                    receiverSession.requestedGain.get() == null &&
                    System.nanoTime() >= receiverSession.settleUntil
            ) {
                "Wait for receiver tuning to settle"
            }
            check(
                receiverSession.wp1.settings?.let {
                    it.receiver == s.receiver &&
                        it.center == s.config.frequencyHz &&
                        it.offset == s.channelOffsetHz
                } == true
            ) {
                "Wait for the pooled receiver to settle"
            }
            val orbit = SatelliteOrbit(elements)
            check(orbit.look(Instant.now(), observer).elevationDeg >= 0) {
                "Satellite is below the horizon"
            }
            disarm("Rearming")
            synchronized(gate) {
                val token = guard.arm(Instant.now(), SystemClock.elapsedRealtimeNanos())
                binding =
                    Binding(
                        token,
                        s.sourceId,
                        s.config.frequencyHz,
                        s.config.sampleRate,
                        s.receiver,
                        decoder,
                    )
                radio.continuousOffset =
                    RadioController.ContinuousOffset(token, radio.channelOffset)
                radio.setPrecisionTracking(true)
                mutable.value =
                    SatelliteReceptionState(
                        true,
                        "${entry.name} · ${profile.label}",
                        profile.downlinkHz,
                        manualOffsetHz,
                        appliedHz = s.config.frequencyHz + s.channelOffsetHz,
                        status = "Doppler active",
                        catalogNumber = entry.catalogNumber,
                        profileId = profile.id,
                    )
                job =
                    serviceScope.launch(Dispatchers.Default) {
                        while (isActive && guard.current(token)) {
                            val now = Instant.now()
                            try {
                                check(
                                    guard.clockValid(token, now, SystemClock.elapsedRealtimeNanos())
                                ) {
                                    "Clock changed; re-arm explicitly"
                                }
                                elements.tuningIssue(now)?.let { error(it) }
                                val look = orbit.look(now, observer)
                                check(look.elevationDeg >= 0) { "Pass ended below horizon" }
                                val delta =
                                    ReceiveDoppler.deltaHz(profile.downlinkHz, look.rangeRateKmS)
                                val target =
                                    ReceiveDoppler.frequencyHz(
                                        profile.downlinkHz,
                                        look.rangeRateKmS,
                                        manualOffsetHz,
                                    )
                                synchronized(radio) {
                                    synchronized(gate) {
                                        if (!guard.current(token)) return@launch
                                        val b = checkNotNull(binding)
                                        val current = radio.state.value
                                        check(
                                            current.running &&
                                                !current.tuningLocked &&
                                                !current.replay &&
                                                !current.simulated &&
                                                current.sourceId == b.source &&
                                                current.config.frequencyHz == b.center &&
                                                current.config.sampleRate == b.rate &&
                                                current.receiver == b.receiver
                                        ) {
                                            "Reception context changed"
                                        }
                                        check(
                                            receiverSession.requestedCenter.get() == 0L &&
                                                receiverSession.requestedGain.get() == null
                                        ) {
                                            "Hardware change pending"
                                        }
                                        check(
                                            target in
                                                current.sourceCapabilities!!.frequencyRangeHz &&
                                                current.config.sampleRate in
                                                    current.sourceCapabilities.sampleRatesAt(target)
                                        ) {
                                            "Correction outside source capabilities"
                                        }
                                        val offset = target - b.center
                                        check(
                                            kotlin.math.abs(offset) <=
                                                current.usableBandwidthHz / 2 - 125000
                                        ) {
                                            "Correction exceeds captured span; Tune the profile again"
                                        }
                                        if (offset.toInt() != radio.channelOffset) {
                                            radio.channelOffset = offset.toInt()
                                            radio.continuousOffset =
                                                RadioController.ContinuousOffset(
                                                    token,
                                                    offset.toInt(),
                                                )
                                            radio.mutable.update {
                                                it.copy(channelOffsetHz = offset.toInt())
                                            }
                                        }
                                        mutable.update {
                                            it.copy(deltaHz = delta, appliedHz = target)
                                        }
                                    }
                                }
                            } catch (e: Exception) {
                                if (guard.current(token))
                                    disarm(e.message ?: "Tracking unavailable")
                                return@launch
                            }
                            delay(
                                100
                            ) // 10 Hz targets; native phase-continuous slew, no catch-up queue.
                        }
                    }
            }
        }
    }
}
