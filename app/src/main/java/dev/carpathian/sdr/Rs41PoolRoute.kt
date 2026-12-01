package dev.carpathian.sdr

import dev.carpathian.sdr.core.decoders.IqClock
import dev.carpathian.sdr.core.decoders.IqWorkerRuntime
import dev.carpathian.sdr.core.decoders.PacketOutput
import dev.carpathian.sdr.core.decoders.rs41.Rs41DemodulatedBatch
import dev.carpathian.sdr.core.decoders.rs41.Rs41Event
import dev.carpathian.sdr.core.decoders.rs41.Rs41IqEngine
import dev.carpathian.sdr.core.decoders.rs41.toPacketOutput

/** Centered RS41 reader for the shared pool. The service chooses one IQ route. */
internal class Rs41PoolRoute(
    private val sourceId: String,
    private val utcMillis: Long?,
    private val pool: Long,
    private val queueBlocks: Int,
    selection: () -> Selection?,
    currentInput: (generation: Int, centerHz: Long) -> Boolean,
    private val publish: (Long, List<PacketOutput>, () -> Boolean) -> Boolean,
    private val runtime: IqWorkerRuntime,
    onError: (String) -> Unit,
) {
    data class Selection(val ticket: Long, val rate: Int, val center: Long)

    private val route = PoolRoute("RS41", selection, ::attach, currentInput, onError)
    @Volatile var summary: String? = null
        private set

    fun start() = route.start()
    fun stop() = route.stop()
    fun signalControl() = route.signalControl()
    fun awaitReady() = route.awaitReady()
    fun awaitClosed() = route.awaitClosed()
    fun finish(fence: PoolRoute.Fence?) = route.finish(fence)

    private fun attach(plan: Selection): PoolRoute.Reader {
        val readerStartCpu = runtime.cpuNanos()
        val batch = Rs41DemodulatedBatch(
            DoubleArray(Rs41IqEngine.MAX_DISCRIMINATOR_SAMPLES),
            IntArray(Rs41IqEngine.MAX_DISCRIMINATOR_SAMPLES),
        )
        val timing = LongArray(6)
        val stats = LongArray(15)
        val modem = Rs41IqEngine()
        val handle = Rs41PoolNative.attach(pool, plan.rate, plan.center, queueBlocks)
        return object : PoolRoute.Reader {
            override val waitSignal = Rs41PoolNative.waitSignal(handle)
            var clock: IqClock? = null
            var pendingGap = false
            var frames = 0L
            var staleReports = 0L

            override fun read(): PoolRoute.Stamp? {
                val count = Rs41PoolNative.read(handle, batch.samples, batch.offsets, timing)
                if (count < 0) return null
                batch.count = count
                return PoolRoute.Stamp(
                    timing[0], timing[1].toInt(), timing[2],
                    first = timing[4], through = timing[5],
                )
            }

            override fun current(epoch: Long) = Rs41PoolNative.current(handle, epoch)
            override fun epoch() = Rs41PoolNative.epoch(handle)
            override fun reached(fence: PoolRoute.Fence) =
                Rs41PoolNative.reached(handle, fence.generation, fence.through)

            override fun deliver(stamp: PoolRoute.Stamp, current: () -> Boolean) {
                val source = clock ?: IqClock(
                    sourceId, "$sourceId-pool-${stamp.generation}-${stamp.epoch}",
                    timing[3].toInt(), stamp.center, utcMillis,
                ).also { clock = it }
                val events = modem.processDemodulated(
                    batch, (timing[5] - timing[4]).toInt(), timing[4], source,
                )
                if (events.isNotEmpty()) {
                    val data = events.count { it is Rs41Event.Frame }
                    if (publish(plan.ticket, events.map(Rs41Event::toPacketOutput), current)) {
                        pendingGap = false
                        frames += data
                    } else {
                        staleReports += data
                    }
                }
            }

            override fun gap() {
                modem.reset("RS41 pool continuity changed")
                clock = null
                pendingGap = true
            }

            override fun finish(current: (() -> Boolean)?): Boolean {
                val end = modem.finish().single().toPacketOutput()
                // RS41 has no buffered data tail. Empty or invalidated attachments can
                // still end the source, subject to the same ticket/selection gate.
                val output = if (pendingGap) listOf(PacketOutput.Gap("RS41 pool continuity changed"), end)
                else listOf(end)
                return publish(plan.ticket, output, current ?: { route.accepts(plan) })
            }

            override fun snapshot(active: Boolean) {
                Rs41PoolNative.stats(handle, stats)
                val cpu = runtime.cpuNanos()
                val readerCpu = if (cpu == null || readerStartCpu == null) -1
                    else (cpu - readerStartCpu).coerceAtLeast(0)
                summary =
                    "RS41 pool active=$active rate=${plan.rate} center=${plan.center} ticket=${plan.ticket} " +
                        "batches=${stats[0]} discriminatorSamples=${stats[1]} " +
                        "outputDrop=${stats[2]} outputDropComplex=${stats[3]} staleBatches=${stats[4]} " +
                        "staleComplex=${stats[5]} rejectedInput=${stats[6]} rejectedComplex=${stats[7]} " +
                        "gaps=${stats[8]} unlocated=${stats[9]} poolSkip=${stats[10]} " +
                        "missingComplex=${stats[11]} workerFailures=${stats[12]} workerCpuNs=${stats[13]} " +
                        "workerInputComplex=${stats[14]} readerCpuNs=$readerCpu " +
                        "validatedFrames=$frames rejectedCandidates=${modem.rejectedCandidates} staleReports=$staleReports " +
                        route.waitSummary()
            }

            override fun retire() = Rs41PoolNative.retire(handle)
            override fun detach() = Rs41PoolNative.detach(handle)
            override fun release() {
                try {
                    modem.close()
                } finally {
                    Rs41PoolNative.release(handle)
                }
            }
        }
    }
}

internal object Rs41PoolNative {
    init { System.loadLibrary("sdr_dsp") }

    external fun attach(pool: Long, rate: Int, center: Long, queueBlocks: Int): Long
    external fun waitSignal(handle: Long): Long

    /** -1 is empty. Timing: epoch, generation, center Hz, rate, first, through exclusive. */
    external fun read(
        handle: Long,
        samples: DoubleArray,
        offsetsComplex: IntArray,
        timing: LongArray,
    ): Int

    external fun current(handle: Long, epoch: Long): Boolean
    external fun epoch(handle: Long): Long
    external fun reached(handle: Long, generation: Int, through: Long): Boolean
    external fun stats(handle: Long, output: LongArray)
    external fun retire(handle: Long)
    external fun detach(handle: Long): Boolean
    external fun release(handle: Long)
}
