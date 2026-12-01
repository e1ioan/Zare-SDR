package dev.carpathian.sdr

import android.content.Context
import dev.carpathian.sdr.core.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.StateFlow

internal enum class ScanHop {
    NCO,
    HARDWARE,
    REOPEN,
}

internal data class ScanTuned(
    val receipt: ChannelRecallReceipt,
    val source: Long,
    val hop: ScanHop,
    val requestedAt: Long,
)

internal interface ScanBackend {
    val observations: StateFlow<ChannelObservation?>

    fun nowMs(): Long

    fun startIssue(): String?

    fun continueIssue(): String? = null

    fun ready(tuned: ScanTuned, elapsedMs: Long) {}

    fun watch(): () -> Unit

    suspend fun apply(channel: Channel, permitted: () -> Boolean): ScanTuned

    fun current(observation: ChannelObservation, tuned: ScanTuned): Boolean

    fun callActive(channel: Channel): Boolean

    fun mute(value: Boolean)
}

/** Service adapter. Owns no Activity, USB permission dialog, alternate DSP path or decoder loop. */
internal class ChannelScanBackend(
    context: Context,
    private val radio: RadioController,
    private val selection: DecoderSelection,
    private val recall: ChannelRecall,
    private val base: StationPreset,
) : ScanBackend {
    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences("radio", Context.MODE_PRIVATE)
    override val observations = radio.channelObservations.state

    override fun nowMs() = System.nanoTime() / 1_000_000

    override fun watch() = radio.channelObservations.watch()

    override fun mute(value: Boolean) {
        radio.scanMuted = value
    }

    override fun startIssue(): String? =
        runCatching {
                val s = radio.state.value
                check(
                    s.running && !s.replay && !s.simulated && radio.session?.alive?.get() == true
                ) {
                    "Start a live receiver first"
                }
                check(!s.tuningLocked) { "Unlock the radio before starting scan" }
                check(
                    !s.capturing &&
                        !s.audioRecording &&
                        !s.audioFinalizing &&
                        !RadioService.player.state.value.active
                ) {
                    "Finish recording/playback before scanning"
                }
                check(s.sourceCapabilities != null) { "Receiver capabilities unavailable" }
                val session = checkNotNull(radio.session)
                check(
                    session.requestedCenter.get() == 0L &&
                        session.requestedGain.get() == null &&
                        System.nanoTime() >= session.settleUntil
                ) {
                    "Wait for tuning to finish before scanning"
                }
            }
            .exceptionOrNull()
            ?.message

    override fun continueIssue(): String? {
        val s = radio.state.value
        return when {
            !s.running || s.replay || s.simulated || radio.session?.alive?.get() != true ->
                "Live receiver stopped"
            s.capturing || s.audioRecording || s.audioFinalizing -> "Scan stopped for recording"
            RadioService.player.state.value.active -> "Scan stopped for playback"
            else -> null
        }
    }

    override fun ready(tuned: ScanTuned, elapsedMs: Long) {
        radio.log(
            "SCAN ready backend=${radio.state.value.sourceCapabilities?.name} hop=${tuned.hop} readyMs=$elapsedMs rate=${tuned.receipt.preset.radio.sampleRate}"
        )
    }

    private fun authorized(permitted: () -> Boolean, action: () -> Unit) {
        check(permitted()) { "Scan cancelled" }
        val prior = radio.channelAction.get()
        radio.channelAction.set(true)
        try {
            check(permitted()) { "Scan cancelled" }
            action()
        } finally {
            radio.channelAction.set(prior)
        }
    }

    override suspend fun apply(channel: Channel, permitted: () -> Boolean): ScanTuned {
        val started = nowMs()
        var hop = ScanHop.HARDWARE
        var center = channel.freqHz
        var replacement: SdrSource? = null
        try {
            val receipt =
                recall.apply(
                    app,
                    prefs,
                    channel,
                    object : ChannelRecallHost {
                        override val busy
                            get() = false

                        override val wavActive
                            get() = RadioService.player.state.value.active

                        override fun currentPreset(): StationPreset {
                            val s = radio.state.value
                            return base.copy(
                                radio =
                                    s.config.copy(
                                        frequencyHz = s.config.frequencyHz + s.channelOffsetHz
                                    ),
                                receiver = s.receiver,
                                volume = s.volume,
                                muted = s.muted,
                            )
                        }

                        override fun validateTarget(
                            channel: Channel,
                            current: RadioState,
                            preset: StationPreset,
                        ) {
                            check(current.running && !current.replay && !current.simulated) {
                                "Live receiver stopped"
                            }
                            val caps =
                                checkNotNull(current.sourceCapabilities) {
                                    "Receiver capabilities unavailable"
                                }
                            caps.validate(preset.radio)
                            check(
                                dev.carpathian.sdr.core.ProcessingRates.vfo(preset.radio.sampleRate)
                            ) {
                                "No receiver path for this sample rate"
                            }
                            val nco = FavoriteScanPolicy.fitsSpan(current, preset, channel.decoder)
                            check(nco || caps.canRetune) {
                                "Receiver cannot retune to this channel"
                            }
                            center =
                                if (nco) current.config.frequencyHz else preset.radio.frequencyHz
                            hop = if (nco) ScanHop.NCO else ScanHop.HARDWARE
                            if (preset.radio.sampleRate != current.config.sampleRate) {
                                replacement = radio.session?.source?.freshSource()
                                check(replacement != null) {
                                    "Backend cannot reopen for this channel's saved rate"
                                }
                                replacement!!.validateConfig(preset.radio)
                                hop = ScanHop.REOPEN
                            }
                            val id = channel.decoder
                            if (id != null) {
                                val tuning =
                                    current.decoderTuningAt(
                                        channel.freqHz,
                                        center,
                                        preset.radio.sampleRate,
                                        preset.receiver,
                                    )
                                val eligibility = decoderMatch(id, tuning, "single")
                                check(eligibility.eligible) { checkNotNull(eligibility.reason) }
                            }
                        }

                        override fun mutate(action: () -> Unit) = authorized(permitted, action)

                        override fun beforeApply(channel: Channel, preset: StationPreset) {}

                        override fun configure(settings: ReceiverSettings) =
                            radio.setReceiver(settings)

                        override suspend fun restore(
                            current: RadioState,
                            preset: StationPreset,
                            decoder: String?,
                        ) {
                            if (hop == ScanHop.REOPEN) {
                                authorized(permitted) { radio.stop("Scan rate change") }
                                withTimeout(10000) {
                                    // Bounded teardown wait; no source is reopened while old owners
                                    // retain it.
                                    while (
                                        !radio.acquisitionIdle || radio.audioWorkers.get() != 0
                                    ) delay(20)
                                }
                                currentCoroutineContext().ensureActive()
                                authorized(permitted) {
                                    val source = checkNotNull(replacement)
                                    radio.start(source, preset.radio, false)
                                    replacement =
                                        null // acquisition now owns cleanup, including startup
                                    // failure
                                }
                            } else
                                authorized(permitted) {
                                    if (current.config.gainIndex != preset.radio.gainIndex)
                                        radio.requestGain(preset.radio.gainIndex)
                                    radio.selectFrequency(
                                        preset.radio.frequencyHz,
                                        forceCenter = hop != ScanHop.NCO,
                                    )
                                }
                        }

                        override fun decoderTuning(current: RadioState, preset: StationPreset) =
                            radio.state.value.decoderTuningAt(
                                preset.radio.frequencyHz,
                                center,
                                preset.radio.sampleRate,
                                preset.receiver,
                            )

                        override fun applied(channel: Channel, preset: StationPreset) {}
                    },
                    scanRequest = true,
                    permitted = permitted,
                )
            return ScanTuned(receipt, radio.state.value.sourceId, hop, started)
        } finally {
            replacement?.close()
        }
    }

    override fun current(observation: ChannelObservation, tuned: ScanTuned): Boolean =
        synchronized(radio) {
            val s = radio.session ?: return@synchronized false
            val state = radio.state.value
            val settings = s.wp1.settings ?: return@synchronized false
            val p = tuned.receipt.preset
            s.alive.get() &&
                state.running &&
                state.sourceId == tuned.source &&
                observation.source == tuned.source &&
                observation.timeMs > tuned.requestedAt &&
                observation.receiver == p.receiver &&
                observation.frequencyHz == p.radio.frequencyHz &&
                state.receiver == p.receiver &&
                state.config.sampleRate == p.radio.sampleRate &&
                state.config.gainIndex == p.radio.gainIndex &&
                s.requestedCenter.get() == 0L &&
                s.requestedGain.get() == null &&
                System.nanoTime() >= s.settleUntil &&
                s.isPoolInputCurrent(observation.generation, observation.centerHz) &&
                settings.revision == observation.revision &&
                settings.offset == observation.offsetHz &&
                settings.receiver == observation.receiver &&
                selection.active.value == tuned.receipt.channel.decoder
        }

    override fun callActive(channel: Channel): Boolean =
        if (channel.decoder == "DSTAR")
            DstarRuntime.state.value.current?.latest?.let {
                it.hz == channel.freqHz &&
                    it.clock.sourceId == "receiver-${radio.state.value.sourceId}"
            } == true
        else if (channel.decoder == "YSF")
            YsfRuntime.state.value.current?.latest?.let {
                it.hz == channel.freqHz &&
                    it.clock.sourceId == "receiver-${radio.state.value.sourceId}"
            } == true
        else if (channel.decoder == "M17")
            M17Runtime.state.value.current?.latest?.let {
                it.hz == channel.freqHz &&
                    it.link.stream &&
                    it.source.sourceId == "receiver-${radio.state.value.sourceId}"
            } == true
        else
            channel.decoder == "DMR" &&
                radio.dmr.calls.value.calls.any {
                    it.active &&
                        it.call.revision == radio.dmr.host.ticket() &&
                        it.latest.source.channelHz == channel.freqHz &&
                        it.latest.source.clock.sourceId == "receiver-${radio.state.value.sourceId}"
                }
}
