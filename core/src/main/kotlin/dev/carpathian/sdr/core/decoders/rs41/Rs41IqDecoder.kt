package dev.carpathian.sdr.core.decoders.rs41

import dev.carpathian.sdr.core.decoders.*

data class Rs41PacketReport(val event: Rs41Event.Frame) : PacketReport {
    override val protocol = "rs41"
    override val source
        get() = event.source

    override val observedSample
        get() = event.observedSample
}

fun Rs41Event.toPacketOutput(): PacketOutput =
    when (this) {
        is Rs41Event.Frame -> PacketOutput.Data(Rs41PacketReport(this))
        is Rs41Event.Gap -> PacketOutput.Gap(reason)
        is Rs41Event.End -> PacketOutput.End
    }

/** Existing v4 plugin boundary; registered by the service alongside AIS and ADS-B. */
class Rs41IqDecoder(
    runtime: IqWorkerRuntime = object : IqWorkerRuntime {},
    private val frontendFactory: ((IqClock) -> Rs41Frontend?)? = null,
) : IqPacketDecoder {
    override val telemetry = IqTelemetry(runtime)
    override val id = "rs41-iq"

    override fun accepts(rate: Int, center: Long) = Rs41IqEngine.accepts(rate, center)

    override fun openWorker(): IqPacketWorker =
        object : IqPacketWorker {
            private val worker =
                Rs41IqWorker(telemetry = telemetry, frontendFactory = frontendFactory)

            override fun offer(iq: ByteArray, count: Int, first: Long, source: IqClock) =
                worker.offer(iq, count, first, source)

            override fun drain() = worker.drain().map(Rs41Event::toPacketOutput)

            override fun finish() = worker.finish()

            override fun close() = worker.close()

            override val failure
                get() = worker.failure

            override val droppedBlocks
                get() = worker.droppedBlocks

            override val evictedEvents
                get() = worker.evictedEvents
        }
}
