package dev.carpathian.sdr

import android.content.SharedPreferences
import androidx.core.content.edit
import dev.carpathian.sdr.core.*
import kotlinx.coroutines.flow.update

fun RadioController.setReceiver(settings: ReceiverSettings) =
    synchronized(this) {
        userCommands.requireUnlocked()
        applyReceiverSettings(settings)
    }

internal fun RadioController.configureUserReceiver(
    settings: ReceiverSettings,
    prefs: SharedPreferences,
) {
    if (!userCommands.allows()) return
    setReceiver(settings)
    prefs.edit {
        putString("demodMode", settings.mode.name)
        putInt("nfmBandwidth", settings.nfmBandwidthHz)
        putBoolean("squelchEnabled", settings.squelchEnabled)
        putInt("squelchDbfs", settings.squelchDbfs)
        putInt("amBandwidth", settings.amBandwidthHz)
        putInt("ssbBandwidth", settings.ssbBandwidthHz)
        putBoolean("amAgc", settings.amAgc)
    }
}

internal fun RadioController.applyReceiverSettings(settings: ReceiverSettings) =
    synchronized(this) {
        if (settings == receiverSettings) return@synchronized
        cancelTracking("Receiver settings changed")
        satelliteIdentity = null
        finishAudioRecording("Receiver settings changed")
        dmr.autoRecorder?.boundary("Receiver settings changed")
        session?.capture?.get()?.boundary("Modulation changed during capture")
        rds.invalidate(
            "Receiver changed",
            keepText = settings.mode == DemodMode.WFM && receiverSettings.mode == DemodMode.WFM,
        )
        packets.host.invalidate("Receiver changed")
        acars.host.invalidate("Receiver changed")
        acars.iq.host.invalidate("Receiver changed")
        ais.invalidate("Receiver changed")
        adsb.invalidate("Receiver changed")
        rs41.invalidate("Receiver changed")
        ism.invalidate("Receiver changed")
        dmr.host.invalidate("Receiver changed")
        if (state.value.running)
            onDecoderTuningChanged?.invoke(
                state.value
                    .decoderTuning()
                    .copy(mode = settings.mode, amBandwidthHz = settings.amBandwidthHz),
                false,
            )
        receiverSettings = settings
        mutable.update { it.copy(receiver = settings) }
        log("RECEIVER $settings")
    }

fun RadioController.requestGain(index: Int?) =
    synchronized(this) {
        userCommands.requireUnlocked()
        val s = session ?: return@synchronized
        if (s.source.capabilities.gain == GainCapabilities.None) return@synchronized
        s.source.capabilities.gain.validate(index)
        queueRfGain(s, GainRequest(index))
    }

internal fun RadioController.requestRfControls(values: Map<String, Int>) =
    synchronized(this) {
        userCommands.requireUnlocked()
        val s = session ?: return@synchronized
        if (!s.alive.get()) return@synchronized
        val source = s.source as? RspSource ?: return@synchronized
        val current = state.value
        val autoIf = values.getValue(RspSource.AUTO_IF_CONTROL)
        require(autoIf in 0..1)
        val gains =
            RspSource.Gains(
                values.getValue(RspSource.LNA_CONTROL),
                values.getValue(RspSource.IF_REDUCTION_CONTROL),
                autoIf == 1,
            )
        source.validateRfSettings(current.config, gains)
        if (values == current.programmedControls && s.requestedGain.get() == null)
            return@synchronized
        queueRfGain(s, GainRequest(null, gains))
    }

private fun RadioController.queueRfGain(s: ReceiverSession, request: GainRequest) {
    cancelTracking("RF controls changed")
    rds.invalidate("RF gain changed", keepText = true)
    packets.host.invalidate("RF gain changed")
    ais.invalidate("RF gain changed")
    adsb.invalidate("RF gain changed")
    rs41.invalidate("RF gain changed")
    ism.invalidate("RF gain changed")
    dmr.host.invalidate("RF gain changed")
    finishAudioRecording("RF gain changed")
    s.requestHardwareGain(request)
}
