package dev.carpathian.sdr.core.decoders.acars

import dev.carpathian.sdr.core.decoders.IqClock

/** Worker-confined native channel bank. Protocol/modem clocks remain in Kotlin. */
class NativeAcarsFrontend(plan: AcarsChannelPlan, clock: IqClock) : AcarsChannelFrontend {
    private val output =
        AcarsPcmBatch(
            Array(plan.channelsHz.size) {
                FloatArray(((16384L * 64000 + clock.sampleRate - 1) / clock.sampleRate).toInt() + 2)
            },
            IntArray(plan.channelsHz.size),
        )
    private var handle: Long

    init {
        System.loadLibrary("sdr_acars")
        handle = create(clock.sampleRate, clock.hardwareCenterHz, plan.channelsHz.toLongArray())
        check(handle != 0L)
    }

    override fun process(iq: ByteArray, count: Int): AcarsPcmBatch {
        check(handle != 0L)
        require(count in 1..16384 && count <= iq.size / 2)
        processNative(handle, iq, count, output.channels, output.counts)
        return output
    }

    override fun close() {
        if (handle != 0L) {
            destroy(handle)
            handle = 0
        }
    }

    private external fun create(rate: Int, center: Long, channels: LongArray): Long

    private external fun processNative(
        handle: Long,
        iq: ByteArray,
        count: Int,
        output: Array<FloatArray>,
        counts: IntArray,
    )

    private external fun destroy(handle: Long)
}
