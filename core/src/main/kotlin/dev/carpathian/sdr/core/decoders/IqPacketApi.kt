package dev.carpathian.sdr.core.decoders

/**
 * Additive v4 IQ companion, never an input to PCM v3. CU8 interleaved I/Q; count and first count
 * COMPLEX samples, borrowed buffers copied by workers.
 */
interface IqPacketDecoder {
    val id: String
    val apiVersion: Int
        get() = 4

    val maxComplexSamples: Int
        get() = 16384

    val telemetry: IqTelemetry?
        get() = null

    fun accepts(rate: Int, center: Long): Boolean

    fun openWorker(): IqPacketWorker
}

interface IqPacketWorker : AutoCloseable {
    /** Worker already invalidates its own generation and clears overflowed input. */
    val overflowRecoverySupported: Boolean
        get() = false

    fun offer(iq: ByteArray, count: Int, first: Long, source: IqClock): Boolean

    fun drain(): List<PacketOutput>

    fun finish()

    val failure: String?
    val droppedBlocks: Long
    val evictedEvents: Long
}

data class IqClock(
    override val sourceId: String,
    override val segmentId: String,
    override val sampleRate: Int,
    override val hardwareCenterHz: Long,
    override val sampleZeroUtcMillis: Long? = null,
) : ReceivedClock {
    override val channelOffsetHz: Long?
        get() = null

    init {
        require(
            sourceId.isNotBlank() &&
                sourceId.length <= 128 &&
                segmentId.isNotBlank() &&
                segmentId.length <= 128
        )
        require(sampleRate in 1..40_000_000 && hardwareCenterHz > 0)
    }

    override fun utcMillis(sample: Long): Long? =
        sampleZeroUtcMillis?.let {
            Math.addExact(
                it,
                Math.addExact(
                    Math.multiplyExact(sample / sampleRate, 1000),
                    sample % sampleRate * 1000 / sampleRate,
                ),
            )
        }
}

/** Raw plugin/reference input uses the exact Float-normalized levels of the IQ pool. */
internal object Cu8Input {
    private val levels = DoubleArray(256) { ((it - 127.5f) / 127.5f).toDouble() }

    fun sample(code: Byte): Double = levels[code.toInt() and 255]
}
