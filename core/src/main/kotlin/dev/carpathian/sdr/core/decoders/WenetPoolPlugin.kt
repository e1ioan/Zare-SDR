package dev.carpathian.sdr.core.decoders

/**
 * v4 registration for external normalized-pool publication through IqPacketHost. The legacy CU8
 * plugin ingress is deliberately unsupported: there is one native pool path.
 */
class WenetPoolPlugin : IqPacketDecoder {
    override val id = "wenet-iq"

    override fun accepts(rate: Int, center: Long) = false

    override fun openWorker(): IqPacketWorker = error("Wenet requires the normalized IQ pool")
}

class WenetPacketReport(
    override val source: IqClock,
    override val observedSample: Long,
    payload: ByteArray,
) : PacketReport {
    override val protocol = "wenet"
    private val bytes = payload.copyOf().also { require(it.size == 256) }

    fun copyPayload() = bytes.copyOf()
}
