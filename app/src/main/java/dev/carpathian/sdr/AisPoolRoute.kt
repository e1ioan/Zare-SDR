package dev.carpathian.sdr

import dev.carpathian.sdr.core.decoders.IqWorkerRuntime
import dev.carpathian.sdr.core.decoders.PacketOutput
import dev.carpathian.sdr.core.decoders.ais.AisDemodulatedBatch
import dev.carpathian.sdr.core.decoders.ais.AisEvent
import dev.carpathian.sdr.core.decoders.ais.AisIqEngine
import dev.carpathian.sdr.core.decoders.ais.AisIqSource
import dev.carpathian.sdr.core.decoders.ais.toPacketOutput

/** Regional AIS reader for the shared pool. The service chooses one IQ route. */
internal class AisPoolRoute(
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

    private val route = PoolRoute("AIS", selection, ::attach, currentInput, onError)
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
        val levels = Array(2) { BooleanArray(AisIqEngine.MAX_LEVELS_PER_CHANNEL) }
        val offsets = IntArray(AisIqEngine.MAX_LEVELS_PER_CHANNEL)
        val batch = AisDemodulatedBatch(levels, arrayOf(offsets, offsets), IntArray(2))
        val timing = LongArray(6)
        val stats = LongArray(15)
        val modem = AisIqEngine()
        val handle = AisPoolNative.attach(pool, plan.rate, plan.center, queueBlocks)
        return object : PoolRoute.Reader {
            override val waitSignal = AisPoolNative.waitSignal(handle)
            var clock: AisIqSource? = null
            var pendingGap = false
            var frames = 0L
            var staleReports = 0L

            override fun read(): PoolRoute.Stamp? {
                val count =
                    AisPoolNative.readV2(
                        handle,
                        levels[0],
                        levels[1],
                        offsets,
                        timing,
                        batch.recovered,
                    )
                if (count < 0) return null
                batch.counts.fill(count)
                return PoolRoute.Stamp(
                    timing[0],
                    timing[1].toInt(),
                    timing[2],
                    first = timing[4],
                    through = timing[5],
                )
            }

            override fun current(epoch: Long) = AisPoolNative.current(handle, epoch)

            override fun epoch() = AisPoolNative.epoch(handle)

            override fun reached(fence: PoolRoute.Fence) =
                AisPoolNative.reached(handle, fence.generation, fence.through)

            override fun deliver(stamp: PoolRoute.Stamp, current: () -> Boolean) {
                val source =
                    clock
                        ?: AisIqSource(
                                sourceId,
                                "$sourceId-pool-${stamp.generation}-${stamp.epoch}",
                                timing[3].toInt(),
                                stamp.center,
                                utcMillis,
                            )
                            .also { clock = it }
                val events =
                    modem.processDemodulated(
                        batch,
                        (timing[5] - timing[4]).toInt(),
                        timing[4],
                        source,
                    )
                if (events.isNotEmpty()) {
                    val data = events.count { it is AisEvent.Message }
                    if (publish(plan.ticket, events.map(AisEvent::toPacketOutput), current)) {
                        pendingGap = false
                        frames += data
                    } else {
                        staleReports += data
                    }
                }
            }

            override fun gap() {
                modem.reset("AIS pool continuity changed")
                clock = null
                pendingGap = true
            }

            override fun finish(current: (() -> Boolean)?): Boolean {
                val recovered =
                    if (current != null && current() && clock != null) {
                        AisPoolNative.finishRecoveryV2(handle, batch.recovered)
                        modem.recoveryTail(batch.recovered).map(AisEvent::toPacketOutput)
                    } else emptyList()
                val end = modem.finish().toPacketOutput()
                val output =
                    (if (pendingGap) listOf(PacketOutput.Gap("AIS pool continuity changed"))
                    else emptyList()) + recovered + end
                val accepted = publish(plan.ticket, output, current ?: { route.accepts(plan) })
                val data = recovered.count { it is PacketOutput.Data }
                if (accepted) frames += data else staleReports += data
                return accepted
            }

            override fun snapshot(active: Boolean) {
                AisPoolNative.stats(handle, stats)
                val cpu = runtime.cpuNanos()
                val readerCpu =
                    if (cpu == null || readerStartCpu == null) -1
                    else (cpu - readerStartCpu).coerceAtLeast(0)
                summary =
                    "AIS pool active=$active rate=${plan.rate} center=${plan.center} ticket=${plan.ticket} " +
                        "batches=${stats[0]} levels/ch=${stats[1]} " +
                        "outputDrop=${stats[2]} outputDropComplex=${stats[3]} staleBatches=${stats[4]} " +
                        "staleComplex=${stats[5]} rejectedInput=${stats[6]} rejectedComplex=${stats[7]} " +
                        "gaps=${stats[8]} unlocated=${stats[9]} poolSkip=${stats[10]} " +
                        "missingComplex=${stats[11]} workerFailures=${stats[12]} workerCpuNs=${stats[13]} " +
                        "workerInputComplex=${stats[14]} readerCpuNs=$readerCpu " +
                        "validatedFrames=$frames crcFailures=${modem.crcFailures} staleReports=$staleReports " +
                        route.waitSummary()
            }

            override fun retire() = AisPoolNative.retire(handle)

            override fun detach() = AisPoolNative.detach(handle)

            override fun release() {
                try {
                    modem.close()
                } finally {
                    AisPoolNative.release(handle)
                }
            }
        }
    }
}

internal object AisPoolNative {
    init {
        System.loadLibrary("sdr_dsp")
    }

    external fun attach(pool: Long, rate: Int, center: Long, queueBlocks: Int): Long

    external fun waitSignal(handle: Long): Long

    /** -1 is empty. Timing: epoch, generation, center Hz, rate, first, through exclusive. */
    external fun readV2(
        handle: Long,
        levelsA: BooleanArray,
        levelsB: BooleanArray,
        offsetsComplex: IntArray,
        timing: LongArray,
        recovered: ByteArray,
    ): Int

    external fun finishRecoveryV2(handle: Long, recovered: ByteArray)

    external fun current(handle: Long, epoch: Long): Boolean

    external fun epoch(handle: Long): Long

    external fun reached(handle: Long, generation: Int, through: Long): Boolean

    external fun stats(handle: Long, output: LongArray)

    external fun retire(handle: Long)

    external fun detach(handle: Long): Boolean

    external fun release(handle: Long)
}
