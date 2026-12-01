package dev.carpathian.sdr.core.decoders.adsb

import dev.carpathian.sdr.core.decoders.*

data class AdsbPacketReport(
    val event: AdsbEvent.Frame,
    val resolvedPosition: AircraftField<AircraftPosition>? = null,
) : PacketReport {
    override val protocol = "adsb"
    override val source
        get() = event.source

    override val observedSample
        get() = event.observedSample
}

fun AdsbEvent.toPacketOutput(): PacketOutput =
    when (this) {
        is AdsbEvent.Frame -> PacketOutput.Data(AdsbPacketReport(this))
        is AdsbEvent.Gap -> PacketOutput.Gap(reason)
        is AdsbEvent.End -> PacketOutput.End
    }

/** Compiles against the existing v4 API. Service-owned live/replay routing shares this worker. */
class AdsbIqDecoder(
    runtime: IqWorkerRuntime = object : IqWorkerRuntime {},
    private val frontendFactory: AdsbFrontendFactory? = null,
) : IqPacketDecoder {
    override val telemetry = IqTelemetry(runtime)
    override val maxComplexSamples = AdsbIqEngine.MAX_COMPLEX_SAMPLES
    override val id = "adsb-modes-iq"

    override fun accepts(rate: Int, center: Long) = AdsbIqEngine.accepts(rate, center)

    override fun openWorker(): IqPacketWorker =
        object : IqPacketWorker {
            private val worker =
                AdsbIqWorker(telemetry = telemetry, frontendFactory = frontendFactory)
            override val overflowRecoverySupported = true

            override fun offer(iq: ByteArray, count: Int, first: Long, source: IqClock) =
                worker.offer(iq, count, first, source)

            override fun drain() = worker.drain().map(AdsbEvent::toPacketOutput)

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
