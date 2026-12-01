package dev.carpathian.sdr

/**
 * Owned exclusively by the audio DSP worker. Native AAudio callback pulls PCM from a lock-free
 * ring. No handle is accessed by UI or acquisition threads.
 */
object NativeAudio {
    init {
        System.loadLibrary("sdr_dsp")
    }

    /** Allocate DSP only. Owner must apply initial settings/output before releasing acquisition. */
    external fun create(sampleRate: Int): Long

    /** Output maintenance by DSP owner only; never restart the RF/DSP source. */
    external fun updateOutput(handle: Long, enabled: Boolean, reopen: Boolean): Boolean

    external fun configure(
        handle: Long,
        mode: Int,
        bandwidthHz: Int,
        squelchDbfs: Float,
        agc: Boolean,
    )

    /**
     * Optional borrowed fixed-64 kHz PCM tap before playback squelch/gain/resampling; returns
     * count.
     */
    external fun process(
        handle: Long,
        iq: ByteArray,
        count: Int,
        gain: Float,
        offsetHz: Int,
        tap: FloatArray?,
    ): Int

    /**
     * New optional native WFM tap: high 32 bits MPX frames at 256 kHz, low 32 bits mono PCM frames
     * at 64 kHz. Actual output counts, not estimated. MPX must be forwarded only from the DSP
     * worker to the bounded RDS worker.
     */
    external fun processMpx(
        handle: Long,
        iq: ByteArray,
        count: Int,
        gain: Float,
        offsetHz: Int,
        tap: FloatArray?,
        mpxTap: FloatArray,
    ): Long

    /** Marks a hardware retune in stream order: fade out, silent gap, filters restart. */
    external fun discontinuity(handle: Long)

    /**
     * [queuedPcm, starvation, droppedPcm, ppm, outputHz, xruns, discontinuities, silentGaps,
     * channelTenthsDbfs, squelchOpen]
     */
    external fun stats(handle: Long): LongArray

    /**
     * Service audio owner: exclusive analog/speech provider; flush old queued audio on epoch
     * change.
     */
    external fun voiceMode(handle: Long, enabled: Boolean, epoch: Long)

    /** Owned 8kHz mono/20ms speech; native output adapts to the existing speaker rate only. */
    external fun pushVoice(handle: Long, pcm: ShortArray, gain: Float, epoch: Long)

    /** Pooled fixed-rate 64 kHz PCM, with conversion for playback only. */
    external fun createWp1Pcm(): Long

    external fun queuedPcm(handle: Long): Long

    external fun pushWp1Pcm(handle: Long, pcm: FloatArray, count: Int, gain: Float)

    external fun flushWp1Pcm(handle: Long)

    external fun destroy(handle: Long)
}
