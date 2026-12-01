package dev.carpathian.sdr.core.decoders

/**
 * Additive v3 companion to PcmDecoder/v2 images. Packet plugins negotiate the ORIGINAL source rate;
 * they never use resampled Android speaker frames.
 */
interface PacketDecoder {
    val id: String
    val apiVersion: Int
        get() = 3

    fun accepts(rate: Int): Boolean

    fun openWorker(): PacketWorker
}

interface PacketWorker : AutoCloseable {
    fun offer(pcm: FloatArray, count: Int, first: Long, source: PacketClock): Boolean

    fun drain(): List<PacketOutput>

    fun finish()

    val failure: String?
    val droppedBlocks: Long
}

/**
 * Protocol-neutral reception clock; concrete PCM/IQ inputs keep their own rate and sample-unit
 * validation. Packet v3 remains source-rate PCM only.
 */
interface ReceivedClock {
    val sourceId: String
    val segmentId: String
    val sampleRate: Int
    val hardwareCenterHz: Long?
    val channelOffsetHz: Long?
    val sampleZeroUtcMillis: Long?

    fun utcMillis(sample: Long): Long?
}

data class PacketClock(
    override val sourceId: String,
    override val segmentId: String,
    override val sampleRate: Int,
    override val hardwareCenterHz: Long? = null,
    override val channelOffsetHz: Long? = null,
    override val sampleZeroUtcMillis: Long? = null,
) : ReceivedClock {
    init {
        require(
            sourceId.isNotBlank() &&
                sourceId.length <= 128 &&
                segmentId.isNotBlank() &&
                segmentId.length <= 128
        )
        require(sampleRate in 8000..96000)
        require(hardwareCenterHz == null || hardwareCenterHz > 0)
        require(channelOffsetHz == null || channelOffsetHz in -2_000_000_000L..2_000_000_000L)
        if (hardwareCenterHz != null && channelOffsetHz != null)
            require(Math.addExact(hardwareCenterHz, channelOffsetHz) > 0)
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

interface PacketReport {
    val protocol: String
    val source: ReceivedClock
    val observedSample: Long
}

sealed interface PacketOutput {
    data class Data(val report: PacketReport) : PacketOutput

    data class Gap(val reason: String) : PacketOutput

    data object End : PacketOutput
}

/** Retained display/export history, independent of worker queues and target state. */
const val PACKET_HISTORY_LIMIT = 100
