package dev.carpathian.sdr.core.decoders.aprs

import dev.carpathian.sdr.core.decoders.*

data class AprsPacketReport(val packet: AprsEvent.Packet) : PacketReport {
    override val protocol = "aprs"
    override val source
        get() = packet.source

    override val observedSample
        get() = packet.observedFlagEndSample
}

class AprsPacketDecoder : PacketDecoder {
    override val id = "aprs-ax25-1200"

    override fun accepts(rate: Int) = rate in 8000..96000

    override fun openWorker(): PacketWorker =
        object : PacketWorker {
            private val worker = AprsWorker()

            override fun offer(pcm: FloatArray, count: Int, first: Long, source: PacketClock) =
                worker.offer(pcm, count, first, source)

            override fun drain() =
                worker.drain().map {
                    when (it) {
                        is AprsEvent.Packet -> PacketOutput.Data(AprsPacketReport(it))
                        is AprsEvent.Gap -> PacketOutput.Gap(it.reason)
                        is AprsEvent.End -> PacketOutput.End
                    }
                }

            override fun finish() = worker.finish()

            override fun close() = worker.close()

            override val failure
                get() = worker.failure

            override val droppedBlocks
                get() = worker.droppedBlocks
        }
}
