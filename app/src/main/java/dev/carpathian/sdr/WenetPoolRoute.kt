package dev.carpathian.sdr

/** Thin adapter: generic PoolRoute owns all threading, currency and EOF sequencing. */
internal class WenetPoolRoute(
    private val pool: Long,
    private val queueBlocks: Int,
    selection: () -> Selection?,
    currentInput: (Int, Long) -> Boolean,
    private val host: BalloonHost,
    private val sourceId: String,
    private val sourcePath: String,
    onError: (String) -> Unit,
) {
    data class Selection(
        val ticket: Long,
        val profile: Int,
        val rate: Int,
        val center: Long,
        val offset: Int,
        val bandwidth: Int,
    )

    private val route = PoolRoute("Balloon", selection, ::attach, currentInput, onError)

    fun start() = route.start()

    fun stop() = route.stop()

    fun awaitReady() = route.awaitReady()

    fun awaitClosed() = route.awaitClosed()

    fun signalControl() = route.signalControl()

    fun finish(fence: PoolRoute.Fence?) = route.finish(fence)

    private fun attach(plan: Selection): PoolRoute.Reader {
        check(WenetPoolNative.apiVersion() == 2 && BalloonImageNative.apiVersion() == 2) {
            "Balloon native API mismatch"
        }
        val handle =
            WenetPoolNative.attach(
                pool,
                plan.profile,
                plan.rate,
                plan.center,
                plan.offset.toDouble(),
                plan.bandwidth.toDouble(),
                queueBlocks,
            )
        host.updateCurrent(plan.ticket, { route.accepts(plan) }) {
            it.copy(
                status = "Searching",
                detectedProfile = -1,
                activeMask =
                    if (plan.profile == BalloonMode.AUTO)
                        BalloonMode.eligible(plan.rate, plan.bandwidth, plan.offset.toLong())
                    else 1 shl plan.profile,
                ssdvRejected = 0,
                ssdvLimited = 0,
                workerStats = emptyList(),
                workerCpuPercent = null,
                processCpuPercent = null,
                diagnosticsRunning = false,
                diagnosticsPhase = "Searching",
            )
        }
        val packets = ByteArray(1024)
        val samples = LongArray(4)
        val timing = LongArray(14)
        val profiles = LongArray(4)
        val stats = LongArray(10)
        val image =
            try {
                host.openImageOwner(plan, sourceId, sourcePath)
            } catch (e: Exception) {
                WenetPoolNative.retire(handle)
                WenetPoolNative.detach(handle)
                WenetPoolNative.release(handle)
                throw e
            }
        return object : PoolRoute.Reader {
            private val worker = LongArray(9)
            private var lastDiagnostics = System.nanoTime()
            private var lastCpu = -1L
            private var lastPhase = ""
            private val started = System.nanoTime()
            private var lastProcessCpu = android.os.Process.getElapsedCpuTime()
            override val waitSignal = WenetPoolNative.waitSignal(handle)
            private var count = 0

            override fun read(): PoolRoute.Stamp? {
                count = WenetPoolNative.read(handle, packets, samples, timing, stats)
                if (count < 0) return null
                return PoolRoute.Stamp(
                    timing[0],
                    timing[1].toInt(),
                    timing[2],
                    first = timing[4],
                    through = timing[5],
                )
            }

            override fun current(epoch: Long) = WenetPoolNative.current(handle, epoch)

            override fun epoch() = WenetPoolNative.epoch(handle)

            override fun reached(fence: PoolRoute.Fence) =
                WenetPoolNative.reached(handle, fence.generation, fence.through)

            override fun deliver(stamp: PoolRoute.Stamp, current: () -> Boolean) {
                val selected = timing[6].toInt()
                val phase = BalloonMode.status(selected, timing[9] != 0L)
                val now = System.nanoTime()
                if (phase != lastPhase) {
                    WenetPoolNative.stats(handle, worker)
                    lastCpu = worker[7]
                    lastProcessCpu = android.os.Process.getElapsedCpuTime()
                    lastDiagnostics = now
                    lastPhase = phase
                    host.updateCurrent(plan.ticket, current) {
                        it.copy(workerCpuPercent = null, processCpuPercent = null)
                    }
                }
                if (now - lastDiagnostics >= 1_000_000_000L) {
                    WenetPoolNative.stats(handle, worker)
                    val percent =
                        if (lastCpu >= 0 && worker[7] >= lastCpu)
                            100.0 * (worker[7] - lastCpu) / (now - lastDiagnostics)
                        else null
                    val processCpu = android.os.Process.getElapsedCpuTime()
                    val processPercent =
                        100.0 * (processCpu - lastProcessCpu) * 1_000_000 / (now - lastDiagnostics)
                    image.diagnostics(worker, percent, processPercent) {
                        current() && host.current(plan.ticket)
                    }
                    android.util.Log.i(
                        "BalloonPerformance",
                        "mode=${plan.profile} detected=$selected activeMask=${timing[8]} detection=$phase rate=${plan.rate} phase=${if (now-started < 10_000_000_000L) "startup" else "steady"} workerCpuPercent=$percent processCpuPercent=$processPercent outputOverflowBlocks=${worker[0]} outputOverflowSamples=${worker[1]} stale=${worker[2]} rejected=${worker[3]} gaps=${worker[4]} knownMissingSamples=${worker[5]} failures=${worker[6]}",
                    )
                    lastProcessCpu = processCpu
                    lastCpu = worker[7]
                    lastDiagnostics = now
                }
                for (i in 0..3) profiles[i] = timing[10 + i]
                image.accept(packets, count, samples, stats, timing[5], profiles) {
                    current() && host.current(plan.ticket)
                }
                host.updateCurrent(plan.ticket, current) {
                    it.copy(
                        status = phase,
                        detectedProfile = if (timing[9] != 0L) selected else -1,
                        eligibleMask = timing[7].toInt(),
                        activeMask = timing[8].toInt(),
                        diagnosticsPhase = phase,
                        diagnosticsRunning = true,
                    )
                }
            }

            override fun gap() = image.gap()

            override fun finish(current: (() -> Boolean)?): Boolean {
                val gate = current ?: { route.accepts(plan) }
                image.finish { gate() && host.current(plan.ticket) }
                host.updateCurrent(plan.ticket, gate) {
                    it.copy(status = "Source ended · ${it.status}", diagnosticsRunning = false)
                }
                return true
            }

            override fun retire() = WenetPoolNative.retire(handle)

            override fun detach() = WenetPoolNative.detach(handle)

            override fun release() {
                try {
                    WenetPoolNative.stats(handle, worker)
                    host.finalDiagnostics(plan.ticket, worker)
                    image.close()
                } finally {
                    WenetPoolNative.release(handle)
                }
            }
        }
    }
}

internal object WenetPoolNative {
    init {
        System.loadLibrary("sdr_dsp")
    }

    external fun apiVersion(): Int

    external fun attach(
        pool: Long,
        profile: Int,
        rate: Int,
        center: Long,
        offset: Double,
        bandwidth: Double,
        queueBlocks: Int,
    ): Long

    external fun read(
        handle: Long,
        packets: ByteArray,
        samples: LongArray,
        timing: LongArray,
        stats: LongArray,
    ): Int

    external fun waitSignal(handle: Long): Long

    external fun current(handle: Long, epoch: Long): Boolean

    external fun epoch(handle: Long): Long

    external fun reached(handle: Long, generation: Int, through: Long): Boolean

    external fun stats(handle: Long, output: LongArray)

    external fun retire(handle: Long)

    external fun detach(handle: Long): Boolean

    external fun release(handle: Long)
}

internal object BalloonImageNative {
    init {
        System.loadLibrary("sdr_dsp")
    }

    external fun apiVersion(): Int

    external fun expireBefore(handle: Long, sample: Long)

    external fun create(session: Long, packetLength: Int): Long

    external fun accept(
        handle: Long,
        data: ByteArray,
        offset: Int,
        session: Long,
        sample: Long,
        millis: Long,
        hz: Long,
    ): Int

    external fun acceptedInfo(handle: Long, metadata: LongArray): Boolean

    external fun info(handle: Long, index: Int, metadata: LongArray): Int

    external fun callsign(handle: Long, callsign: Long, id: Int): String?

    external fun snapshot(handle: Long, callsign: Long, id: Int, metadata: LongArray): ByteArray?

    external fun releaseImage(handle: Long, callsign: Long, id: Int): Boolean

    external fun finish(handle: Long)

    external fun close(handle: Long)
}
