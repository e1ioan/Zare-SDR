package dev.carpathian.sdr.core.decoders.ais

import dev.carpathian.sdr.core.ProcessingRates
import dev.carpathian.sdr.core.decoders.*

data class AisPacketReport(val event: AisEvent.Message) : PacketReport {
    override val protocol = "ais"
    override val source
        get() =
            event.source.let {
                IqClock(
                    it.sourceId,
                    it.segmentId,
                    it.sampleRate,
                    it.hardwareCenterHz,
                    it.sampleZeroUtcMillis,
                )
            }

    override val observedSample
        get() = event.observedSample
}

fun AisEvent.toPacketOutput(): PacketOutput =
    when (this) {
        is AisEvent.Message -> PacketOutput.Data(AisPacketReport(this))
        is AisEvent.Gap -> PacketOutput.Gap(reason)
        is AisEvent.End -> PacketOutput.End
    }

class AisIqDecoder(
    runtime: IqWorkerRuntime = object : IqWorkerRuntime {},
    private val frontendFactory: ((AisIqSource) -> AisDemodulator?)? = null,
) : IqPacketDecoder {
    override val telemetry = IqTelemetry(runtime)
    override val maxComplexSamples = AisIqEngine.MAX_COMPLEX_SAMPLES
    override val id = "ais-dual-iq"

    override fun accepts(rate: Int, center: Long) =
        (dev.carpathian.sdr.core.IqRatePlan.integerDecimable(rate, 128000) &&
            ProcessingRates.coarse(rate) &&
            ProcessingRates.fitsRawBlock(rate)) && center in 161990000..162010000

    override fun openWorker(): IqPacketWorker =
        object : IqPacketWorker {
            private val worker =
                AisIqWorker(telemetry = telemetry, frontendFactory = frontendFactory)
            override val overflowRecoverySupported = true

            override fun offer(iq: ByteArray, count: Int, first: Long, source: IqClock) =
                worker.offer(
                    iq,
                    count,
                    first,
                    AisIqSource(
                        source.sourceId,
                        source.segmentId,
                        source.sampleRate,
                        source.hardwareCenterHz,
                        source.sampleZeroUtcMillis,
                    ),
                )

            override fun drain() = worker.drain().map(AisEvent::toPacketOutput)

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
