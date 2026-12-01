package dev.carpathian.sdr.core.decoders

/**
 * Portable default; the Android adapter supplies actual per-thread CPU time and native scheduling
 * priority. No Android dependency in a decoder algorithm.
 */
interface IqWorkerRuntime {
    fun now(): Long = System.nanoTime()

    fun cpuNanos(): Long? = null

    fun onThreadStart() {}

    fun nativePriority(): Int? = null
}

data class IqWorkerStats(
    val starts: Long = 0,
    val blocks: Long = 0,
    val samples: Long = 0,
    val inputNanos: Long = 0,
    val wallNanos: Long = 0,
    val cpuNanos: Long = 0,
    val cpuInputNanos: Long = 0,
    val lastWallNanos: Long = 0,
    val lastInputNanos: Long = 0,
    val maxBlockRatio: Double = 0.0,
    val waitNanos: Long = 0,
    val maxWaitNanos: Long = 0,
    val queueDepth: Int = 0,
    val highWater: Int = 0,
    val capacity: Int = 8,
    val discardedQueued: Long = 0,
    val discardedResults: Long = 0,
    val discardedOutputs: Long = 0,
    val engineResets: Long = 0,
    val crcFailures: Long = 0,
    val unverifiedParity: Long = 0,
    val unsupported: Long = 0,
    val candidates: Long = 0,
    val frames: Long = 0,
    val threadName: String = "not started",
    val javaPriority: Int? = null,
    val nativePriority: Int? = null,
    val schedulingError: String? = null,
)

/**
 * One meter per decoder instance/host. Reset epochs exclude late measurements from a retired
 * worker. Scalar work once per block, never once per sample.
 */
class IqTelemetry(val runtime: IqWorkerRuntime = object : IqWorkerRuntime {}) {
    private var epoch = 0L
    private var state = IqWorkerStats()

    @Synchronized fun token() = epoch

    @Synchronized
    fun reset() {
        epoch++
        state = IqWorkerStats()
    }

    @Synchronized fun snapshot() = state

    fun cpu() = runCatching { runtime.cpuNanos() }.getOrNull()

    @Synchronized
    fun started(token: Long, capacity: Int, error: String?) {
        if (token != epoch) return
        state =
            state.copy(
                starts = state.starts + 1,
                capacity = capacity,
                threadName = Thread.currentThread().name,
                javaPriority = Thread.currentThread().priority,
                nativePriority = runCatching { runtime.nativePriority() }.getOrNull(),
                schedulingError = error,
            )
    }

    @Synchronized
    fun queued(token: Long, depth: Int) {
        if (token == epoch)
            state = state.copy(queueDepth = depth, highWater = maxOf(state.highWater, depth))
    }

    @Synchronized
    fun discard(token: Long, queued: Int = 0, outputs: Int = 0, results: Int = 0) {
        if (token == epoch)
            state =
                state.copy(
                    discardedQueued = state.discardedQueued + queued,
                    discardedOutputs = state.discardedOutputs + outputs,
                    discardedResults = state.discardedResults + results,
                )
    }

    /** Finite EOF work consumes no new input samples or block-duration budget. */
    @Synchronized
    fun completedTail(token: Long, wall: Long, cpu: Long?, frames: Long) {
        if (token != epoch) return
        state =
            state.copy(
                wallNanos = state.wallNanos + wall.coerceAtLeast(0),
                cpuNanos = state.cpuNanos + (cpu?.coerceAtLeast(0) ?: 0),
                frames = state.frames + frames,
            )
    }

    @Synchronized
    fun processed(
        token: Long,
        count: Int,
        rate: Int,
        wall: Long,
        cpu: Long?,
        wait: Long,
        reset: Boolean,
        crc: Long,
        parity: Long,
        unsupported: Long,
        candidates: Long,
        frames: Long,
    ) {
        if (token != epoch) return
        val duration = count * 1_000_000_000L / rate
        state =
            state.copy(
                blocks = state.blocks + 1,
                samples = state.samples + count,
                inputNanos = state.inputNanos + duration,
                wallNanos = state.wallNanos + wall.coerceAtLeast(0),
                cpuNanos = state.cpuNanos + (cpu?.coerceAtLeast(0) ?: 0),
                cpuInputNanos = state.cpuInputNanos + if (cpu != null) duration else 0,
                lastWallNanos = wall,
                lastInputNanos = duration,
                maxBlockRatio =
                    maxOf(state.maxBlockRatio, wall.toDouble() / duration.coerceAtLeast(1)),
                waitNanos = state.waitNanos + wait.coerceAtLeast(0),
                maxWaitNanos = maxOf(state.maxWaitNanos, wait),
                engineResets = state.engineResets + if (reset) 1 else 0,
                crcFailures = state.crcFailures + crc,
                unverifiedParity = state.unverifiedParity + parity,
                unsupported = state.unsupported + unsupported,
                candidates = state.candidates + candidates,
                frames = state.frames + frames,
            )
    }
}

data class IqInputStats(
    val offeredBlocks: Long = 0,
    val offeredSamples: Long = 0,
    val acceptedBlocks: Long = 0,
    val rejectedInput: Long = 0,
    val incompatible: Long = 0,
    val staleOffers: Long = 0,
    val queueOverflows: Long = 0,
    val workerRefusals: Long = 0,
    val workerFailures: Long = 0,
    val sourceGaps: Long = 0,
    val missingSamples: Long = 0,
    val controlResets: Long = 0,
    val recoveryResets: Long = 0,
    val workerStarts: Long = 0,
    val minBlock: Int = 0,
    val maxBlock: Int = 0,
    val limit: Int = 0,
    val firstSample: Long? = null,
    val nextSample: Long? = null,
    val gapExpected: Long? = null,
    val gapActual: Long? = null,
    val minArrivalNanos: Long? = null,
    val maxArrivalNanos: Long = 0,
    val lockWaitNanos: Long = 0,
    val maxLockWaitNanos: Long = 0,
    val offerNanos: Long = 0,
    val maxOfferNanos: Long = 0,
    val lastReject: String = "none",
    val lastReset: String = "none",
    val worker: IqWorkerStats? = null,
)
