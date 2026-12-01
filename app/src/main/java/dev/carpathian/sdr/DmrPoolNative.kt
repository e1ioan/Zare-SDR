package dev.carpathian.sdr

/** Native bridge for Main's single DMR owner. See docs/WP3_DMR_POOL.md. */
internal object DmrPoolNative {
    init {
        System.loadLibrary("sdr_dsp")
    }

    external fun attach(
        wp1: Long,
        rate: Int,
        center: Long,
        channel: Long,
        queueBlocks: Int,
    ): Long

    /** Returns -1 when empty. Zero is a valid batch during FIR startup. */
    external fun read(handle: Long, pcm: ShortArray, timing: LongArray): Int

    external fun current(handle: Long, epoch: Long): Boolean

    external fun waitSignal(handle: Long): Long

    external fun epoch(handle: Long): Long

    external fun reached(handle: Long, generation: Int, through: Long): Boolean

    external fun stats(handle: Long, output: LongArray): Boolean

    external fun retire(handle: Long): Boolean

    external fun detach(handle: Long): Boolean

    external fun release(handle: Long)
}
