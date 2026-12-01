package dev.carpathian.sdr.core.decoders.rs41

import dev.carpathian.sdr.core.decoders.IqClock

/** Worker-confined CU8 FIR/decimation/FM; source-relative offsets survive JNI. */
class NativeRs41Frontend(source: IqClock) : Rs41Frontend {
    private var handle: Long
    private val output = Rs41DemodulatedBatch(DoubleArray(1024), IntArray(1024))

    init {
        require(Rs41IqEngine.accepts(source.sampleRate, source.hardwareCenterHz))
        System.loadLibrary("sdr_rs41")
        handle = create(source.sampleRate)
        check(handle != 0L) { "Cannot create native RS41 frontend" }
    }

    override fun process(iq: ByteArray, count: Int): Rs41DemodulatedBatch {
        check(handle != 0L)
        require(count in 1..16384 && count <= iq.size / 2)
        output.count = processNative(handle, iq, count, output.samples, output.offsets)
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
        samples: DoubleArray,
        offsets: IntArray,
    ): Int

    private external fun destroy(handle: Long)
}
