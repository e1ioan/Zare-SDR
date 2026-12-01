package dev.carpathian.sdr.core.decoders.ism

import dev.carpathian.sdr.core.decoders.*

data class IsmPacketReport(val event: IsmEvent.Reading) : PacketReport {
    override val protocol = "ism"
    override val source
        get() = event.source

    override val observedSample
        get() = event.observedSample
}

fun IsmEvent.toPacketOutput(): PacketOutput =
    when (this) {
        is IsmEvent.Reading -> PacketOutput.Data(IsmPacketReport(this))
        is IsmEvent.Gap -> PacketOutput.Gap(reason)
        is IsmEvent.End -> PacketOutput.End
    }

/** Existing v4 plugin boundary. Service-owned live and IQ replay use this same plugin. */
class IsmIqDecoder(
    runtime: IqWorkerRuntime = object : IqWorkerRuntime {},
    private val frontendFactory: ((IqClock) -> IsmFrontend?)? = null,
) : IqPacketDecoder {
    override val telemetry = IqTelemetry(runtime)
    override val id = "ism-iq"

    override fun accepts(rate: Int, center: Long) = IsmIqEngine.accepts(rate, center)

    override fun openWorker(): IqPacketWorker =
        object : IqPacketWorker {
            private val worker =
                IsmIqWorker(telemetry = telemetry, frontendFactory = frontendFactory)

            override fun offer(iq: ByteArray, count: Int, first: Long, source: IqClock) =
                worker.offer(iq, count, first, source)

            override fun drain() = worker.drain().map(IsmEvent::toPacketOutput)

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
