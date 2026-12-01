package dev.carpathian.sdr

import dev.carpathian.sdr.core.decoders.IqClock
import dev.carpathian.sdr.core.decoders.IqWorkerRuntime
import dev.carpathian.sdr.core.decoders.voice.NativeDmrBackend
import dev.carpathian.sdr.core.decoders.voice.VoiceHost
import dev.carpathian.sdr.core.decoders.voice.VoiceSource
import kotlin.math.abs

/** Normalized-pool DMR adapter. Codec and event delivery run on VoiceHost's owner. */
internal class DmrPoolRoute(
    private val host: VoiceHost,
    private val sourceId: String,
    private val pool: Long,
    private val rate: Int,
    private val queueBlocks: Int,
    center: () -> Long,
    offset: () -> Int,
    currentInput: (Int, Long) -> Boolean,
    onReport: (String) -> Unit,
    private val runtime: IqWorkerRuntime,
) {
    private data class Selection(val ticket: Long, val center: Long, val channel: Long)

    private val route =
        PoolRoute(
            "DMR",
            selection = {
                val hz = center()
                val delta = offset().toLong()
                host
                    .pooledTicket(sourceId)
                    ?.takeIf { abs(delta) <= rate / 2 - 8000 }
                    ?.let { Selection(it, hz, hz + delta) }
            },
            attach = ::attach,
            currentInput = currentInput,
            onError = {
                host.failPool(sourceId, it)
                onReport("DMR pool: $it")
            },
        )

    @Volatile
    var summary = "DMR input=pool"
        private set

    fun start() {
        host.setPoolWake(sourceId, route::signalControl)
        route.start(host::runPoolReader)
    }

    fun stop() = route.stop()

    fun awaitReady() = route.awaitReady()

    fun awaitClosed() {
        route.awaitClosed()
        host.setPoolWake(sourceId, null)
    }

    fun finish(fence: PoolRoute.Fence?) {
        if (!route.finish(fence)) host.finishPool(sourceId, null, null, null)
    }

    private fun attach(plan: Selection): PoolRoute.Reader {
        val pcm = ShortArray(770)
        val timing = LongArray(9)
        val stats = LongArray(14)
        val input = VoiceSource(IqClock(sourceId, sourceId, rate, plan.center), plan.channel)
        val handle = DmrPoolNative.attach(pool, rate, plan.center, plan.channel, queueBlocks)
        return object : PoolRoute.Reader {
            override val waitSignal = DmrPoolNative.waitSignal(handle)
            var count = -1
            var revision = -1L
            var backend: NativeDmrBackend? = null

            override fun read(): PoolRoute.Stamp? {
                count = DmrPoolNative.read(handle, pcm, timing)
                return if (count < 0) null
                else PoolRoute.Stamp(timing[0], timing[1].toInt(), timing[2])
            }

            override fun current(epoch: Long) = DmrPoolNative.current(handle, epoch)

            override fun epoch() = DmrPoolNative.epoch(handle)

            override fun reached(fence: PoolRoute.Fence) =
                DmrPoolNative.reached(handle, fence.generation, fence.through)

            override fun deliver(stamp: PoolRoute.Stamp, current: () -> Boolean) {
                if (backend == null) {
                    val opened =
                        host.openPoolEpoch(sourceId, plan.ticket, input, timing[4], current)
                            ?: return
                    revision = opened.first
                    backend = opened.second
                }
                if (!current()) return
                val start = runtime.now()
                val cpu = runtime.cpuNanos()
                val reviewAtStart = host.reviewTicket()
                checkNotNull(backend).setShowUnverifiedFrames(host.options().showUnverifiedFrames)
                val batch =
                    checkNotNull(backend)
                        .processPcm(pcm, count, timing[5], timing[6], timing[7], revision)
                val cpuEnd = runtime.cpuNanos()
                host.publishPoolBatch(
                    revision,
                    batch.copy(reviewEpoch = reviewAtStart),
                    input,
                    timing[6],
                    timing[7],
                    runtime.now() - start,
                    if (cpu != null && cpuEnd != null) (cpuEnd - cpu).coerceAtLeast(0) else 0,
                )
            }

            override fun gap() {
                host.poolGap(sourceId, plan.ticket)
                backend?.close()
                backend = null
            }

            override fun finish(current: (() -> Boolean)?): Boolean {
                val reviewAtFinish = host.reviewTicket()
                val tail =
                    if (current?.invoke() == true)
                        backend?.finishBatch(revision)?.copy(reviewEpoch = reviewAtFinish)
                    else null
                return host.finishPool(sourceId, plan.ticket, revision, tail)
            }

            override fun snapshot(active: Boolean) {
                if (!DmrPoolNative.stats(handle, stats)) return
                summary =
                    "DMR input=pool active=$active batches=${stats[0]} pcm=${stats[1]} " +
                        "outputDrop=${stats[2]} outputDropComplex=${stats[3]} stale=${stats[4]} " +
                        "staleComplex=${stats[5]} rejected=${stats[6]} rejectedComplex=${stats[7]} " +
                        "gaps=${stats[8]} unlocated=${stats[9]} poolSkip=${stats[10]} " +
                        "missingComplex=${stats[11]} workerFailures=${stats[12]} workerCpuNs=${stats[13]} ${route.waitSummary()}"
            }

            override fun retire() {
                DmrPoolNative.retire(handle)
            }

            override fun detach() = DmrPoolNative.detach(handle)

            override fun release() {
                try {
                    backend?.close()
                } finally {
                    DmrPoolNative.release(handle)
                }
            }
        }
    }
}
