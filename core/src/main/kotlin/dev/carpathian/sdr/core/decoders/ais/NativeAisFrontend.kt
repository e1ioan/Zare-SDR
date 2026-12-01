package dev.carpathian.sdr.core.decoders.ais

/** Worker-confined channelization and FM discriminator; Kotlin retains timing/HDLC/parsing. */
class NativeAisFrontend(source: AisIqSource) : AisDemodulator {
    private var handle: Long
    private val output =
        AisDemodulatedBatch(Array(2) { BooleanArray(512) }, Array(2) { IntArray(512) }, IntArray(2))

    init {
        System.loadLibrary("sdr_ais")
        handle = createV2(source.sampleRate, source.hardwareCenterHz)
        check(handle != 0L) { "Cannot create native AIS frontend" }
    }

    override fun process(iq: ByteArray, count: Int): AisDemodulatedBatch {
        check(handle != 0L)
        require(count in 1..16384 && count <= iq.size / 2)
        processNativeV2(
            handle,
            iq,
            count,
            output.levels,
            output.offsets,
            output.counts,
            output.recovered,
        )
        return output
    }

    override fun finishRecovery(): ByteArray {
        check(handle != 0L)
        finishRecoveryV2(handle, output.recovered)
        return output.recovered
    }

    override fun close() {
        if (handle != 0L) {
            destroy(handle)
            handle = 0
        }
    }

    private external fun createV2(rate: Int, center: Long): Long

    private external fun processNativeV2(
        handle: Long,
        iq: ByteArray,
        count: Int,
        levels: Array<BooleanArray>,
        offsets: Array<IntArray>,
        counts: IntArray,
        recovered: ByteArray,
    )

    private external fun finishRecoveryV2(handle: Long, recovered: ByteArray)

    private external fun destroy(handle: Long)
}
