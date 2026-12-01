package dev.carpathian.sdr

import dev.carpathian.sdr.core.decoders.IqClock
import dev.carpathian.sdr.core.decoders.PacketOutput
import dev.carpathian.sdr.core.decoders.acars.AcarsChannelPlan
import dev.carpathian.sdr.core.decoders.acars.AcarsIqEngine
import dev.carpathian.sdr.core.decoders.acars.AcarsPcmBatch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** One owner for native control and the modem reader. Acquisition only pushes to the pool. */
internal class AcarsPoolRoute(
    private val sourceId: String,
    private val utcMillis: Long?,
    private val port: Port,
    private val selection: () -> Selection?,
    private val currentInput: (generation: Int, centerHz: Long) -> Boolean,
    private val publish: (Long, List<PacketOutput>, () -> Boolean) -> Boolean,
    private val onError: (String) -> Unit,
) {
    data class Selection(val plan: AcarsChannelPlan, val ticket: Long)

    data class Diagnostics(
        val sourceId: String,
        val ticket: Long,
        val planId: String,
        val active: Boolean,
        val summary: String,
    )

    interface Port {
        fun attach(plan: AcarsChannelPlan): Long

        /** Timing order: epoch, generation, center, rate, origin, first PCM, source through. */
        fun read(handle: Long, pcm: Array<FloatArray>, timing: LongArray): Int

        fun waitSignal(handle: Long): Long = 0

        fun current(handle: Long, epoch: Long): Boolean

        fun reached(handle: Long, fence: PoolRoute.Fence): Boolean

        fun stats(handle: Long, values: LongArray)

        fun detach(handle: Long): Boolean

        fun retire(handle: Long)

        fun release(handle: Long)
    }

    private val mutableDiagnostics = MutableStateFlow<Diagnostics?>(null)
    val diagnostics = mutableDiagnostics.asStateFlow()
    val summary: String? get() = diagnostics.value?.summary
    private var staleReports = 0L

    private val route: PoolRoute<Selection> = PoolRoute(
        "ACARS", selection, ::attach, currentInput,
        onError = { message ->
            selection()?.let { requested ->
                publish(requested.ticket, listOf(PacketOutput.Gap(message))) { routeCanEnd(requested) }
            }
            onError(message)
        },
    )

    fun start() = route.start()
    fun stop() = route.stop()
    fun signalControl() = route.signalControl()
    fun awaitReady() = route.awaitReady()
    fun finish(fence: PoolRoute.Fence?) = route.finish(fence)
    fun awaitClosed() = route.awaitClosed()

    private fun attach(requested: Selection): PoolRoute.Reader {
        val modem = AcarsIqEngine(requested.plan)
        val pcm = AcarsPcmBatch(
            Array(requested.plan.channelsHz.size) { FloatArray(1024) },
            IntArray(requested.plan.channelsHz.size),
        )
        val handle = try {
            port.attach(requested.plan)
        } catch (error: Throwable) {
            modem.close()
            throw error
        }
        return object : PoolRoute.Reader {
            override val waitSignal = port.waitSignal(handle)
            val timing = LongArray(7)
            val stats = LongArray(11)
            var clock: IqClock? = null
            var epoch = 0L
            var count = 0
            var frames = 0L

            override fun read(): PoolRoute.Stamp? {
                count = port.read(handle, pcm.channels, timing)
                return if (count == 0) null else PoolRoute.Stamp(timing[0], timing[1].toInt(), timing[2])
            }

            override fun current(epoch: Long) = port.current(handle, epoch)
            override fun reached(fence: PoolRoute.Fence) = port.reached(handle, fence)

            private fun send(events: List<PacketOutput>, current: () -> Boolean): Boolean {
                if (events.isEmpty()) return false
                val decoded = events.count { it is PacketOutput.Data }
                return if (publish(requested.ticket, events, current)) {
                    frames += decoded
                    events.last() == PacketOutput.End
                } else {
                    staleReports += decoded
                    false
                }
            }

            override fun deliver(stamp: PoolRoute.Stamp, current: () -> Boolean) {
                if (clock == null || epoch != stamp.epoch) {
                    epoch = stamp.epoch
                    clock = IqClock(
                        sourceId, "$sourceId-pool-${stamp.generation}-$epoch",
                        timing[3].toInt(), stamp.center, utcMillis,
                    )
                }
                pcm.counts.fill(count)
                send(modem.processPoolPcm(pcm, timing[5], timing[4], checkNotNull(clock), epoch, timing[6]), current)
            }

            override fun finish(current: (() -> Boolean)?): Boolean =
                if (current != null) send(modem.finish(), current)
                else send(listOf(PacketOutput.End)) { routeCanEnd(requested) }

            override fun snapshot(active: Boolean) {
                port.stats(handle, stats)
                val summary =
                    "ACARS pool batches=${stats[0]} pcm/ch=${stats[1]} outputDrop=${stats[2]} " +
                        "outputDropComplex=${stats[3]} staleBatches=${stats[4]} rejectedInput=${stats[5]} " +
                        "poolSkip=${stats[6]} gaps=${stats[7]} unlocated=${stats[8]} " +
                        "workerFailures=${stats[9]} workerCpuNs=${stats[10]} ${route.waitSummary()} staleReports=$staleReports validatedFrames=$frames"
                mutableDiagnostics.value =
                    Diagnostics(sourceId, requested.ticket, requested.plan.id, active, summary)
            }

            override fun retire() = port.retire(handle)
            override fun detach() = port.detach(handle)
            override fun release() {
                try {
                    modem.close()
                } finally {
                    port.release(handle)
                }
            }
        }
    }

    private fun routeCanEnd(requested: Selection) = route.accepts(requested)

    companion object {
        fun native(pool: Long): Port =
            object : Port {
                override fun attach(plan: AcarsChannelPlan) =
                    Jni.attach(pool, plan.id, plan.channelsHz.toLongArray())

                override fun read(handle: Long, pcm: Array<FloatArray>, timing: LongArray) =
                    Jni.read(handle, pcm, timing)

                override fun waitSignal(handle: Long) = Jni.waitSignal(handle)

                override fun current(handle: Long, epoch: Long) = Jni.current(handle, epoch)

                override fun reached(handle: Long, fence: PoolRoute.Fence) =
                    Jni.reached(handle, fence.generation, fence.through)

                override fun stats(handle: Long, values: LongArray) = Jni.stats(handle, values)

                override fun detach(handle: Long) = Jni.detach(handle)

                override fun retire(handle: Long) = Jni.retire(handle)

                override fun release(handle: Long) = Jni.release(handle)
            }
    }

    private object Jni {
        init {
            System.loadLibrary("sdr_dsp")
        }

        external fun attach(pool: Long, id: String, frequencies: LongArray): Long

        external fun read(handle: Long, pcm: Array<FloatArray>, timing: LongArray): Int

        external fun waitSignal(handle: Long): Long

        external fun current(handle: Long, epoch: Long): Boolean

        external fun reached(handle: Long, generation: Int, through: Long): Boolean

        external fun stats(handle: Long, values: LongArray)

        external fun detach(handle: Long): Boolean

        external fun retire(handle: Long)

        external fun release(handle: Long)
    }
}
