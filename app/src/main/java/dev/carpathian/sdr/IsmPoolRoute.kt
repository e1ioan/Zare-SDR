package dev.carpathian.sdr

import dev.carpathian.sdr.core.decoders.IqClock
import dev.carpathian.sdr.core.decoders.IqWorkerRuntime
import dev.carpathian.sdr.core.decoders.PacketOutput
import dev.carpathian.sdr.core.decoders.ism.IsmEvent
import dev.carpathian.sdr.core.decoders.ism.IsmFskBatch
import dev.carpathian.sdr.core.decoders.ism.IsmIqEngine
import dev.carpathian.sdr.core.decoders.ism.IsmPulseBatch
import dev.carpathian.sdr.core.decoders.ism.toPacketOutput

/** Centered ISM reader for the shared pool. The service chooses one IQ route. */
internal class IsmPoolRoute(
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
    data class Selection(
        val ticket: Long,
        val rate: Int,
        val center: Long,
        val usableBandwidth: Int = rate,
    )

    private val route = PoolRoute("ISM", selection, ::attach, currentInput, onError)
    @Volatile
    var summary: String? = null
        private set

    fun start() = route.start()

    fun stop() = route.stop()

    fun signalControl() = route.signalControl()

    fun awaitReady() = route.awaitReady()

    fun awaitClosed() = route.awaitClosed()

    fun finish(fence: PoolRoute.Fence?) = route.finish(fence)

    private fun attach(plan: Selection): PoolRoute.Reader {
        val readerStartCpu = runtime.cpuNanos()
        val batch = IsmPulseBatch()
        val fskBatch = IsmFskBatch()
        val timing = LongArray(6)
        val stats = LongArray(15)
        val modem = IsmIqEngine()
        val handle =
            IsmPoolNative.attach(pool, plan.rate, plan.center, queueBlocks, plan.usableBandwidth)
        return object : PoolRoute.Reader {
            override val waitSignal = IsmPoolNative.waitSignal(handle)
            var clock: IqClock? = null
            var pendingGap = false
            var readings = 0L
            var staleReports = 0L

            override fun read(): PoolRoute.Stamp? {
                val count =
                    IsmPoolNative.read(
                        handle,
                        batch.types,
                        batch.highs,
                        batch.gaps,
                        batch.offsets,
                        timing,
                        fskBatch.values,
                        fskBatch.meta,
                        fskBatch.centers,
                    )
                if (count < 0) return null
                batch.count = count
                return PoolRoute.Stamp(
                    timing[0],
                    timing[1].toInt(),
                    timing[2],
                    first = timing[4],
                    through = timing[5],
                )
            }

            override fun current(epoch: Long) = IsmPoolNative.current(handle, epoch)

            override fun epoch() = IsmPoolNative.epoch(handle)

            override fun reached(fence: PoolRoute.Fence) =
                IsmPoolNative.reached(handle, fence.generation, fence.through)

            override fun deliver(stamp: PoolRoute.Stamp, current: () -> Boolean) {
                val source =
                    clock
                        ?: IqClock(
                                sourceId,
                                "$sourceId-pool-${stamp.generation}-${stamp.epoch}",
                                timing[3].toInt(),
                                stamp.center,
                                utcMillis,
                            )
                            .also { clock = it }
                val events =
                    modem.processPulses(
                        batch,
                        (timing[5] - timing[4]).toInt(),
                        timing[4],
                        source,
                        fskBatch,
                    )
                if (events.isNotEmpty()) {
                    val data = events.count { it is IsmEvent.Reading }
                    if (publish(plan.ticket, events.map(IsmEvent::toPacketOutput), current)) {
                        pendingGap = false
                        readings += data
                    } else {
                        staleReports += data
                    }
                }
            }

            override fun gap() {
                modem.reset("ISM pool continuity changed")
                clock = null
                pendingGap = true
            }

            override fun finish(current: (() -> Boolean)?): Boolean {
                val events = modem.finish()
                val data = events.count { it is IsmEvent.Reading }
                val tail = events.map(IsmEvent::toPacketOutput)
                val output =
                    if (pendingGap) listOf(PacketOutput.Gap("ISM pool continuity changed")) + tail
                    else tail
                val accepted = publish(plan.ticket, output, current ?: { route.accepts(plan) })
                if (accepted) readings += data else staleReports += data
                return accepted
            }

            override fun snapshot(active: Boolean) {
                IsmPoolNative.stats(handle, stats)
                val cpu = runtime.cpuNanos()
                val readerCpu =
                    if (cpu == null || readerStartCpu == null) -1
                    else (cpu - readerStartCpu).coerceAtLeast(0)
                summary =
                    "ISM pool active=$active rate=${plan.rate} center=${plan.center} ticket=${plan.ticket} " +
                        "batches=${stats[0]} pulseEvents=${stats[1]} " +
                        "outputDrop=${stats[2]} outputDropComplex=${stats[3]} staleBatches=${stats[4]} " +
                        "staleComplex=${stats[5]} rejectedInput=${stats[6]} rejectedComplex=${stats[7]} " +
                        "gaps=${stats[8]} unlocated=${stats[9]} poolSkip=${stats[10]} " +
                        "missingComplex=${stats[11]} workerFailures=${stats[12]} workerCpuNs=${stats[13]} " +
                        "workerInputComplex=${stats[14]} readerCpuNs=$readerCpu " +
                        "validatedReadings=$readings staleReports=$staleReports " +
                        "fskBursts=${modem.fskBursts} fskOverlong=${modem.fskDiscardedLong} " +
                        route.waitSummary()
            }

            override fun retire() = IsmPoolNative.retire(handle)

            override fun detach() = IsmPoolNative.detach(handle)

            override fun release() {
                try {
                    modem.close()
                } finally {
                    IsmPoolNative.release(handle)
                }
            }
        }
    }
}

internal object IsmPoolNative {
    init {
        System.loadLibrary("sdr_dsp")
    }

    external fun attach(
        pool: Long,
        rate: Int,
        center: Long,
        queueBlocks: Int,
        usableBandwidth: Int,
    ): Long

    external fun waitSignal(handle: Long): Long

    /** -1 is empty. Timing: epoch, generation, center Hz, rate, first, through exclusive. */
    external fun read(
        handle: Long,
        types: IntArray,
        highs: DoubleArray,
        gaps: DoubleArray,
        offsetsComplex: IntArray,
        timing: LongArray,
        fskValues: ShortArray,
        fskMeta: IntArray,
        fskCenters: LongArray,
    ): Int

    external fun current(handle: Long, epoch: Long): Boolean

    external fun epoch(handle: Long): Long

    external fun reached(handle: Long, generation: Int, through: Long): Boolean

    external fun stats(handle: Long, output: LongArray)

    external fun retire(handle: Long)

    external fun detach(handle: Long): Boolean

    external fun release(handle: Long)
}
