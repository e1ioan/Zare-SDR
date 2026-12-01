package dev.carpathian.sdr

import android.content.Context
import android.content.SharedPreferences
import dev.carpathian.sdr.core.*
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.*

/** Presentation/startup effects remain with their existing owners; recall decisions live here. */
internal interface ChannelRecallHost {
    val busy: Boolean
    val wavActive: Boolean

    fun currentPreset(): StationPreset

    fun beforeApply(channel: Channel, preset: StationPreset)

    fun configure(settings: ReceiverSettings)

    suspend fun restore(current: RadioState, preset: StationPreset, decoder: String?)

    fun validateTarget(channel: Channel, current: RadioState, preset: StationPreset) {}

    fun mutate(action: () -> Unit) = action()

    fun decoderTuning(current: RadioState, preset: StationPreset): DecoderTuning =
        if (current.running)
            current.decoderTuningAt(
                preset.radio.frequencyHz,
                preset.radio.frequencyHz,
                preset.radio.sampleRate,
                preset.receiver,
            )
        else preset.decoderTuning()

    fun applied(channel: Channel, preset: StationPreset)
}

internal data class ChannelRecallReceipt(val channel: Channel, val preset: StationPreset)

/**
 * One key preparation, validation and application path for manual recall and the service scanner.
 */
internal class ChannelRecall(
    private val radio: RadioController,
    private val selection: DecoderSelection,
    private val loadKey: (suspend (Context, String) -> Pair<DmrSavedKey, ByteArray>)? =
        { context, ref ->
            requireNotNull(distributionDmrKeyStore(context)).load(ref)
        },
) {
    private val sequence = AtomicLong()
    // Receiver and decoder mutations call the same service hook as manual tuning.
    // A coroutine context element limits this marker to the recall, even across suspension.
    private val applying = ThreadLocal<Boolean>()

    fun cancel() {
        if (applying.get() != true) sequence.incrementAndGet()
    }

    suspend fun apply(
        context: Context,
        prefs: SharedPreferences,
        channel: Channel,
        host: ChannelRecallHost,
        scanRequest: Boolean = false,
        forReceiverStart: Boolean = false,
        permitted: () -> Boolean = { radio.userCommands.allows() },
    ): ChannelRecallReceipt {
        check(permitted()) { "Channel recall cancelled or radio locked" }
        val request = sequence.incrementAndGet()
        fun requireCurrent() {
            if (request != sequence.get()) throw CancellationException("Channel recall superseded")
            check(permitted()) { "Channel recall cancelled or radio locked" }
        }
        val before = radio.state.value
        check(!forReceiverStart || !before.running) { "Receiver is already running" }
        val commandRevision = radio.channelCommandRevision.get()
        fun available(s: RadioState) =
            decoderReconfigurationAllowed(
                if (scanRequest) s.copy(tuningLocked = false) else s,
                false,
                host.busy,
            )
        check(available(before)) {
            "Unlock tuning and finish recordings before recalling a channel"
        }
        check(!host.wavActive && !(before.running && (before.replay || before.simulated))) {
            "Stop WAV/test/replay before recalling a channel."
        }
        var prepared: Pair<DmrSavedKey, ByteArray>? = null
        try {
            val revision = M17Runtime.vaultRevision
            val keyRef = channel.dmrKeyRef
            val unavailable =
                if (channel.decoder in setOf("DMR", "M17") && keyRef != null && loadKey != null) {
                    try {
                        withContext(Dispatchers.IO) { prepared = loadKey(context, keyRef) }
                        val m17 =
                            dev.carpathian.sdr.core.decoders.M17KeyProfile.fromVault(
                                prepared!!.first.algorithm
                            ) != null
                        (channel.decoder == "M17") != m17
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        true
                    }
                } else false
            currentCoroutineContext().ensureActive()
            requireCurrent()
            val current = radio.state.value
            check(
                current.running == before.running &&
                    current.sourceId == before.sourceId &&
                    current.config == before.config &&
                    current.receiver == before.receiver &&
                    current.channelOffsetHz == before.channelOffsetHz &&
                    (scanRequest || radio.channelCommandRevision.get() == commandRevision)
            ) {
                "Receiver changed during channel recall"
            }
            check(available(current) && !host.wavActive) { "Receiver is busy or locked" }
            channel.sampleRate?.let { saved ->
                selectedReceiverCapabilities(context, current)?.let { caps ->
                    require(saved in caps.sampleRatesAt(channel.freqHz)) {
                        "Saved rate ${dev.carpathian.sdr.core.formatIqRate(saved)} unavailable at this frequency"
                    }
                }
            }
            val decoder = channel.decoder
            val p =
                channel
                    .resolve(host.currentPreset())
                    .let { current.receiverPreset(it, protocol = decoder, acarsPlan = "single") }
                    .let {
                        it.copy(
                            step =
                                prefs.getLong(
                                    "channelStepV1:${channel.id}",
                                    if (channel.legacySnapshot != null) it.step
                                    else StepDefaults.forReceiver(channel.freqHz, channel.mode),
                                )
                        )
                    }
            if (current.running) {
                current.sourceCapabilities?.validate(p.radio)
            }
            host.validateTarget(channel, current, p)
            withContext(applying.asContextElement(true)) {
                host.mutate {
                    requireCurrent()
                    host.beforeApply(channel, p)
                    selection.active.value?.let { selection.setEnabled(it, false) }
                    if (decoder == "ACARS") radio.acars.choosePreset("single")
                    host.configure(p.receiver)
                }
                requireCurrent()
                host.restore(current, p, decoder)
                host.mutate {
                    requireCurrent()
                    decoder?.let {
                        if (forReceiverStart) selection.preparePlayback(it)
                        else selection.setEnabled(it, true, host.decoderTuning(current, p))
                    }
                    if (decoder == "M17") {
                        val profile =
                            prepared
                                ?.first
                                ?.algorithm
                                ?.let(dev.carpathian.sdr.core.decoders.M17KeyProfile::fromVault)
                        M17Runtime.selectKey(
                            keyRef,
                            profile,
                            prepared?.second,
                            p.radio.frequencyHz,
                            revision,
                        )
                    } else {
                        M17Runtime.selectKey(null, null, null, 0, revision)
                        if (decoder == "DMR") {
                            radio.dmr.applySavedKey(
                                prepared?.first?.takeUnless { unavailable },
                                prepared?.second,
                                p.radio.frequencyHz,
                            )
                            if (unavailable) radio.dmr.reportUnavailableChannelKey()
                        }
                    }
                    host.applied(channel, p)
                }
            }
            return ChannelRecallReceipt(channel, p)
        } finally {
            prepared?.second?.fill(0)
        }
    }
}

/**
 * Only explicit Start uses channel defaults. No timer, tuning callback or automatic source start.
 */
internal fun savedChannelForReceiverStart(
    catalog: ChannelCatalog,
    activeId: String?,
    frequencyHz: Long,
    mode: DemodMode,
    selectedDecoder: String?,
): Channel? =
    if (!catalog.ready || selectedDecoder != null) null
    else catalog.tunedChannel(activeId, frequencyHz, mode)?.takeIf { it.decoder != null }
