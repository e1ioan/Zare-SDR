package dev.carpathian.sdr

import dev.carpathian.sdr.core.*
import java.util.Locale
import java.util.concurrent.CountDownLatch

internal object Wp1Native {
    init {
        System.loadLibrary("sdr_dsp")
    }

    external fun open(
        rate: Int,
        blockComplex: Int,
        center: Long,
        mode: Int,
        offset: Int,
        bandwidth: Int,
        agc: Boolean,
        squelch: Float,
    ): Long

    external fun configure(
        handle: Long,
        generation: Int,
        mode: Int,
        offset: Int,
        bandwidth: Int,
        agc: Boolean,
        squelch: Float,
    ): Long

    external fun trackOffset(handle: Long, generation: Int, revision: Long, offset: Int): Boolean

    external fun push(
        handle: Long,
        bytes: ByteArray,
        complexCount: Int,
        cs16: Boolean,
        first: Long,
        center: Long,
        generation: Int,
        gap: Boolean,
    ): Boolean

    external fun pushSlice(
        handle: Long,
        bytes: ByteArray,
        offset: Int,
        complexCount: Int,
        bytesPerComplex: Int,
        first: Long,
        center: Long,
        generation: Int,
        gap: Boolean,
    ): Boolean

    external fun readPcm(
        handle: Long,
        generation: Int,
        revision: Long,
        raw: FloatArray,
        playback: FloatArray,
        metadata: LongArray,
    ): Int

    external fun readMpx(
        handle: Long,
        generation: Int,
        revision: Long,
        mpx: FloatArray,
        metadata: LongArray,
    ): Int

    external fun waitSignal(handle: Long): Long

    external fun mpxDrops(handle: Long): Long

    external fun readSpectrum(
        handle: Long,
        generation: Int,
        sequence: Long,
        bins: FloatArray,
        metadata: LongArray,
    ): Double

    external fun epoch(handle: Long, audio: Boolean): Long

    external fun rateCounters(handle: Long): LongArray?

    external fun snapshot(handle: Long, output: LongArray): Boolean

    external fun close(handle: Long)
}

/** Acquisition owns push/configure. The audio and spectrum readers retire before destruction. */
internal class Wp1Stream(
    val rate: Int,
    private val blockComplex: Int,
    center: Long,
    offset: Int,
    receiver: ReceiverSettings,
) {
    data class Settings(
        val generation: Int,
        val center: Long,
        val receiver: ReceiverSettings,
        val offset: Int,
        val acarsTicket: Long,
        val packetTicket: Long,
        val rdsTicket: Long,
        val revision: Long,
        val trackingToken: Long = 0,
    )

    // Partition the source block evenly so the last slot costs the same time depth.
    // 1024 frames is the PCM transfer ABI, at the declared PCM processing clock.
    val sliceSize: Int = run {
        val limit = ProcessingRates.blockLimit(rate).coerceAtLeast(1)
        val parts = (blockComplex + limit - 1) / limit
        (blockComplex + parts - 1) / parts
    }
    val handle =
        Wp1Native.open(
            rate,
            sliceSize,
            center,
            receiver.mode.nativeId,
            offset,
            receiver.nativeBandwidth,
            receiver.amAgc,
            receiver.nativeSquelch,
        )
    val readers = CountDownLatch(2)
    @Volatile
    var settings: Settings? = null
        private set

    private var submitted = 0L
    private var publishedGeneration = 0
    private var publishedThrough = 0L

    // Called only on the acquisition owner after the source has finished.
    fun eofFence(): PoolRoute.Fence? =
        if (submitted == 0L) null else PoolRoute.Fence(publishedGeneration, publishedThrough)

    fun push(
        block: BorrowedIqBlock,
        generation: Int,
        center: Long,
        receiver: ReceiverSettings,
        offset: Int,
        acarsTicket: Long,
        packetTicket: Long,
        rdsTicket: Long,
        trackingToken: Long = 0,
    ) {
        val prior = settings
        if (
            prior == null ||
                prior.generation != generation ||
                prior.center != center ||
                prior.receiver != receiver ||
                prior.offset != offset
        ) {
            val continuous =
                trackingToken != 0L &&
                    prior != null &&
                    prior.generation == generation &&
                    prior.center == center &&
                    prior.receiver == receiver &&
                    Wp1Native.trackOffset(handle, generation, prior.revision, offset)
            val revision =
                if (continuous) prior!!.revision
                else
                    Wp1Native.configure(
                        handle,
                        generation,
                        receiver.mode.nativeId,
                        offset,
                        receiver.nativeBandwidth,
                        receiver.amAgc,
                        receiver.nativeSquelch,
                    )
            settings =
                Settings(
                    generation,
                    center,
                    receiver,
                    offset,
                    acarsTicket,
                    packetTicket,
                    rdsTicket,
                    revision,
                    trackingToken,
                )
        } else if (
            prior.acarsTicket != acarsTicket ||
                prior.packetTicket != packetTicket ||
                prior.rdsTicket != rdsTicket ||
                prior.trackingToken != trackingToken
        ) {
            settings =
                prior.copy(
                    acarsTicket = acarsTicket,
                    packetTicket = packetTicket,
                    rdsTicket = rdsTicket,
                    trackingToken = trackingToken,
                )
        }
        var offset = 0
        val stride = block.format.bytesPerComplex
        while (offset < block.complexCount) {
            val count = minOf(sliceSize, block.complexCount - offset)
            val first = block.firstComplexSample + offset
            if (
                Wp1Native.pushSlice(
                    handle,
                    block.bytes,
                    offset * stride,
                    count,
                    stride,
                    first,
                    center,
                    generation,
                    offset == 0 && block.discontinuity != null,
                )
            ) {
                submitted++
                publishedGeneration = generation
                publishedThrough = first + count
            }
            offset += count
        }
    }

    /** After acquisition signals EOF, the audio owner waits through its last pool block. */
    fun vfoReached(snapshot: LongArray): Boolean {
        if (!Wp1Native.snapshot(handle, snapshot)) return false
        check(snapshot[14] == 0L && snapshot[15] == 0L) { "WP1 native processing failed" }
        return snapshot[5] + snapshot[6] == submitted
    }

    fun summary(values: LongArray): String? {
        if (!Wp1Native.snapshot(handle, values)) return null
        fun ratio(ns: Long, samples: Long): String =
            if (ns < 0 || samples == 0L) "n/a"
            else "%.3f".format(Locale.US, ns / 1e9 * rate / samples)
        val nominalMs = values[0] * sliceSize * 1000 / rate
        return "WP1 rate=$rate pushComplex=$sliceSize history=${values[0]}/${values[1]} slots nominalDepthMs=$nominalMs " +
            "published=${values[2]} incomingDropBlocks=${values[3]} incomingDropComplex=${values[4]} " +
            "vfoSkip=${values[6]} fftSkip=${values[8]} pcmQueueDrop=${values[12]} mpxQueueDrop=${Wp1Native.mpxDrops(handle)} stalePcm=${values[13]} " +
            "callbackFailures=${values[14]} rejectedVfoBlocks=${values[15]} " +
            "vfoCpu/input=${ratio(values[10], values[7])} fftCpu/input=${ratio(values[11], values[9])}"
    }
}
