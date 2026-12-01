package dev.carpathian.sdr.core.decoders.ism

import dev.carpathian.sdr.core.decoders.IqClock

/** Worker-confined FIR/envelope; only sparse timed pulse events cross JNI. */
class NativeIsmFrontend(source: IqClock) : IsmFrontend {
    private var handle: Long
    private val output = IsmPulseBatch()

    init {
        require(IsmIqEngine.accepts(source.sampleRate, source.hardwareCenterHz))
        System.loadLibrary("sdr_ism")
        handle = create(source.sampleRate)
        check(handle != 0L) { "Cannot create native ISM frontend" }
    }

    override fun process(iq: ByteArray, count: Int, first: Long): IsmPulseBatch {
        check(handle != 0L)
        require(
            count in 1..16384 &&
                count <= iq.size / 2 &&
                first >= 0 &&
                first <= Long.MAX_VALUE / 2 - count
        )
        output.count =
            processNative(
                handle,
                iq,
                count,
                first,
                output.types,
                output.highs,
                output.gaps,
                output.offsets,
            )
        return output
    }

    override fun close() {
        if (handle != 0L) {
            destroy(handle)
            handle = 0
        }
    }

    private external fun create(rate: Int): Long

    private external fun processNative(
        handle: Long,
        iq: ByteArray,
        count: Int,
        first: Long,
        types: IntArray,
        highs: DoubleArray,
        gaps: DoubleArray,
        offsets: IntArray,
    ): Int

    private external fun destroy(handle: Long)
}
