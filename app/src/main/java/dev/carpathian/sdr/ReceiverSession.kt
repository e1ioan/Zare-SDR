package dev.carpathian.sdr

import dev.carpathian.sdr.core.*
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** Service-owned processing state; no Activity or screen lifecycle ownership. */
internal class ReceiverSession(
    val acquisition: AcquisitionSession,
    val id: Long,
    val centerHz: AtomicLong,
    val wp1: Wp1Stream,
    private val endTextMonitor: (Long) -> Unit = {},
) {
    val source
        get() = acquisition.source

    @Volatile var identifyEnding = false
    val requestedCenter = AtomicLong(0)
    val requestedGain = AtomicReference<GainRequest?>(null)
    val displayEpoch = AtomicLong(0)
    val targetReplaySeek = AtomicLong(0)
    val targetTuningRevision = AtomicLong(0)
    @Volatile var settleUntil = 0L
    var nextTuneAt = 0L
    var discardRemaining = 0L
    val alive = AtomicBoolean(true)
    val skipped = AtomicLong()
    @Volatile var vfoPool: PoolRoute<Unit>? = null
    var acarsPool: AcarsPoolRoute? = null
    var aisPool: AisPoolRoute? = null
    var balloonPool: WenetPoolRoute? = null
    var rs41Pool: Rs41PoolRoute? = null
    var ismPool: IsmPoolRoute? = null
    var adsbPool: AdsbPoolRoute? = null
    var m17Pool: PoolRoute<M17Selection>? = null
    var ysfPool: PoolRoute<YsfSelection>? = null
    var dstarPool: PoolRoute<DstarSelection>? = null
    var dmrPool: DmrPoolRoute? = null

    fun requestHardwareCenter(frequencyHz: Long) {
        requestedCenter.set(frequencyHz)
        if (frequencyHz != centerHz.get()) {
            endTextMonitor(id)
            targetTuningRevision.incrementAndGet()
            RadioService.signalId.invalidate(this, "Receiver retuned.")
        }
        acarsPool?.signalControl()
        aisPool?.signalControl()
        rs41Pool?.signalControl()
        balloonPool?.signalControl()
        m17Pool?.signalControl()
        ysfPool?.signalControl()
        dstarPool?.signalControl()
        ismPool?.signalControl()
        adsbPool?.signalControl()
        vfoPool?.signalControl()
    }

    fun requestHardwareGain(request: GainRequest) {
        requestedGain.set(request)
        RadioService.signalId.inputChanged(this)
        acarsPool?.signalControl()
        aisPool?.signalControl()
        rs41Pool?.signalControl()
        balloonPool?.signalControl()
        m17Pool?.signalControl()
        ysfPool?.signalControl()
        dstarPool?.signalControl()
        ismPool?.signalControl()
        adsbPool?.signalControl()
        vfoPool?.signalControl()
    }

    fun isPoolInputCurrent(generation: Int, center: Long) =
        alive.get() &&
            requestedCenter.get() == 0L &&
            requestedGain.get() == null &&
            generation.toLong() == displayEpoch.get() &&
            center == centerHz.get()

    fun stopPoolRoutes() {
        endTextMonitor(id)
        RadioService.signalId.invalidate(this, "IQ reception stopped.")
        acarsPool?.stop()
        aisPool?.stop()
        rs41Pool?.stop()
        balloonPool?.stop()
        ismPool?.stop()
        adsbPool?.stop()
        m17Pool?.stop()
        ysfPool?.stop()
        dstarPool?.stop()
        dmrPool?.stop()
        vfoPool?.stop()
    }

    val wp1Summary = AtomicReference<String?>(null)
    val rspStartupCheckpoint = AtomicReference<String?>(null)
    val spectrumSummary = AtomicReference("Spectrum Welch: waiting for input")
    var audioFeedCalls = 0L
    var audioFeedNanos = 0L
    var audioFeedMaxNanos = 0L
    var audioFeedOver1ms = 0L
    val inputEnded = AtomicBoolean(false)
    val decoderFinished = CountDownLatch(1)
    val audioReady = CountDownLatch(1)
    val audioStage = AtomicReference("starting worker")
    val pcmQueued = AtomicLong()
    val capture = AtomicReference<RawIqCapture?>(null)
    val audioSummary = AtomicReference("audio=opening")
}

internal data class GainRequest(val index: Int?, val rspGains: RspSource.Gains? = null)
