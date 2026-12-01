package dev.carpathian.sdr

import dev.carpathian.sdr.core.decoders.IqClock
import dev.carpathian.sdr.core.decoders.IqWorkerRuntime
import dev.carpathian.sdr.core.decoders.PacketOutput
import dev.carpathian.sdr.core.decoders.adsb.AdsbEvent
import dev.carpathian.sdr.core.decoders.adsb.AdsbIqEngine
import dev.carpathian.sdr.core.decoders.adsb.toPacketOutput

internal fun adsbQueueBlocks(sourceRate: Int, blockComplex: Int): Int =
    dev.carpathian.sdr.core.ProcessingRates.queueBlocks(sourceRate, blockComplex)

/** Wideband ADS-B reader for the shared pool. The service chooses one IQ route. */
internal class AdsbPoolRoute(
    private val sourceId: String,
    private val sampleZeroUtcAt: (Long) -> Long?,
    private val pool: Long,
    private val queueBlocks: Int,
    selection: () -> Selection?,
    currentInput: (generation: Int, centerHz: Long) -> Boolean,
    private val publish: (Long, List<PacketOutput>, () -> Boolean) -> Boolean,
    private val runtime: IqWorkerRuntime,
    onError: (String) -> Unit,
) {
    data class Selection(val ticket: Long, val rate: Int, val center: Long)

    private val route = PoolRoute("ADS-B", selection, ::attach, currentInput, onError)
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
        val magnitudes = DoubleArray(AdsbIqEngine.MAX_POOL_COMPLEX_SAMPLES)
        val timing = LongArray(9)
        val stats = LongArray(16)
        val modem = AdsbIqEngine()
        val handle = AdsbPoolNative.attach(pool, plan.rate, plan.center, queueBlocks)
        return object : PoolRoute.Reader {
            override val waitSignal = AdsbPoolNative.waitSignal(handle)
            var clock: IqClock? = null
            var pendingGap = false
            var frames = 0L
            var staleReports = 0L
            var count = 0

            override fun read(): PoolRoute.Stamp? {
                count = AdsbPoolNative.read(handle, magnitudes, timing)
                if (count < 0) return null
                return PoolRoute.Stamp(
                    timing[0], timing[1].toInt(), timing[2],
                    first = timing[4], through = timing[5],
                )
            }

            override fun current(epoch: Long) = AdsbPoolNative.current(handle, epoch)
            override fun epoch() = AdsbPoolNative.epoch(handle)
            override fun reached(fence: PoolRoute.Fence) =
                AdsbPoolNative.reached(handle, fence.generation, fence.through)

            override fun deliver(stamp: PoolRoute.Stamp, current: () -> Boolean) {
                val source =
                    clock
                        ?: IqClock(
                                sourceId,
                                "$sourceId-pool-${stamp.generation}-${stamp.epoch}",
                                timing[3].toInt(),
                                stamp.center,
                                sampleZeroUtcAt(timing[4]),
                            )
                            .also { clock = it }
                send(
                    modem.processPoolMagnitudes(
                        magnitudes,
                        count,
                        timing[4],
                        timing[5],
                        timing[7],
                        timing[8],
                        source,
                    ),
                    current,
                )
            }

            private fun packet(event: AdsbEvent): PacketOutput {
                if (event is AdsbEvent.Frame) {
                    // SigMF may date a later capture without interrupting the IQ stream.
                    val utc = sampleZeroUtcAt(event.observedSample)
                    if (utc != event.source.sampleZeroUtcMillis) {
                        return event
                            .copy(source = event.source.copy(sampleZeroUtcMillis = utc))
                            .toPacketOutput()
                    }
                }
                return event.toPacketOutput()
            }

            private fun send(events: List<AdsbEvent>, current: () -> Boolean): Boolean {
                if (events.isEmpty()) return false
                val data = events.count { it is AdsbEvent.Frame }
                if (!publish(plan.ticket, events.map(::packet), current)) {
                    staleReports += data
                    return false
                }
                pendingGap = false
                frames += data
                return events.last() is AdsbEvent.End
            }

            override fun gap() {
                modem.reset("ADS-B pool continuity changed")
                clock = null
                pendingGap = true
            }

            override fun finish(current: (() -> Boolean)?): Boolean {
                // Only a current epoch may scan the captured short-frame tail.
                if (current != null) return send(modem.finish(), current)
                val end = AdsbEvent.End(null, null)
                val events = if (pendingGap) listOf(AdsbEvent.Gap("ADS-B pool continuity changed"), end)
                else listOf(end)
                return send(events) { route.accepts(plan) }
            }

            override fun snapshot(active: Boolean) {
                AdsbPoolNative.stats(handle, stats)
                val cpu = runtime.cpuNanos()
                val readerCpu = if (cpu == null || readerStartCpu == null) -1
                    else (cpu - readerStartCpu).coerceAtLeast(0)
                summary =
                    "ADS-B pool active=$active processing=unified rate=${plan.rate} scannerRate=${AdsbIqEngine.scannerRate(plan.rate)} center=${plan.center} ticket=${plan.ticket} " +
                        "batches=${stats[0]} magnitudes=${stats[1]} " +
                        "outputDrop=${stats[2]} outputDropComplex=${stats[3]} staleBatches=${stats[4]} " +
                        "staleComplex=${stats[5]} rejectedInput=${stats[6]} rejectedComplex=${stats[7]} " +
                        "gaps=${stats[8]} unlocated=${stats[9]} poolSkip=${stats[10]} " +
                        "missingComplex=${stats[11]} workerFailures=${stats[12]} workerCpuNs=${stats[13]} " +
                        "peakQueueBlocks=${stats[15]} queueCapacity=$queueBlocks workerInputComplex=${stats[14]} readerCpuNs=$readerCpu " +
                        "candidates=${modem.candidates} validatedFrames=$frames decodedFrames=${modem.frames} " +
                        "crcFailures=${modem.crcFailures} unverifiedParity=${modem.unverifiedParity} " +
                        "unsupported=${modem.unsupported} staleReports=$staleReports " +
                        route.waitSummary()
            }

            override fun retire() = AdsbPoolNative.retire(handle)
            override fun detach() = AdsbPoolNative.detach(handle)
            override fun release() {
                try {
                    modem.close()
                } finally {
                    AdsbPoolNative.release(handle)
                }
            }
        }
    }
}

internal object AdsbPoolNative {
    init { System.loadLibrary("sdr_dsp") }

    external fun attach(pool: Long, rate: Int, center: Long, queueBlocks: Int): Long
    external fun waitSignal(handle: Long): Long

    /**
     * -1 means empty; zero is a consumed source block. Timing contains epoch, generation, center,
     * source rate, source first/through, format, first scanner index and original segment origin.
     */
    external fun read(handle: Long, magnitudes: DoubleArray, timing: LongArray): Int

    external fun current(handle: Long, epoch: Long): Boolean
    external fun epoch(handle: Long): Long
    external fun reached(handle: Long, generation: Int, through: Long): Boolean
    external fun stats(handle: Long, output: LongArray)
    external fun retire(handle: Long)
    external fun detach(handle: Long): Boolean
    external fun release(handle: Long)
}
