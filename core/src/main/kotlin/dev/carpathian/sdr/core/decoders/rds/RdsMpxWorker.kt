package dev.carpathian.sdr.core.decoders.rds

import dev.carpathian.sdr.core.decoders.PcmWork
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicLong

/**
 * Bounded RDS-only worker, intentionally independent of Android sources, service and UI. The
 * producer must call this on a non-realtime DSP source worker, NOT from AAudio. All results carry
 * the generation; consumers MUST compare it to currentGeneration again at display/use time. This
 * prevents an in-flight old decode leaking across an asynchronous retune even if the callback was
 * already enqueued to main thread.
 */
class RdsMpxWorker(private val onEvent: (RdsWorkerResult) -> Unit) : AutoCloseable {
    sealed interface Job {
        val epoch: Long

        data class Start(
            override val epoch: Long,
            val source: String,
            val segment: String,
            val first: Long,
        ) : Job

        data class Data(override val epoch: Long, val first: Long, val buffer: FloatArray) : Job
    }

    sealed interface RdsWorkerResult {
        val epoch: Long

        data class Clear(override val epoch: Long, val reason: String) : RdsWorkerResult

        data class Decoded(override val epoch: Long, val event: RdsEvent) : RdsWorkerResult

        data class Progress(override val epoch: Long, val metrics: RdsFrontendMetrics) :
            RdsWorkerResult
    }

    companion object {
        const val MAX_PENDING_CHUNKS = 8
        const val MAX_BLOCK_SAMPLES = 4096
    }

    private val monitor = Object()
    private val queue = ArrayDeque<Job>(MAX_PENDING_CHUNKS + 1)
    private val generation = AtomicLong()
    private var expected: Long? = null
    private var accepting = false
    private var closing = false
    private var inFlight = 0
    private val worker =
        Thread({ runDecoder() }, "Zare-RDS-MPX").apply {
            isDaemon = true
            start()
        }
    val currentGeneration: Long
        get() = generation.get()

    fun isCurrent(epoch: Long): Boolean = generation.get() == epoch

    val pendingChunks: Int
        get() = synchronized(monitor) { queue.size + inFlight }

    /** Retune/source change: invalidate before any prior worker event can be used. */
    fun start(sourceId: String, segmentId: String, firstSourceSample: Long): Long {
        require(sourceId.isNotBlank() && segmentId.isNotBlank() && firstSourceSample >= 0)
        synchronized(monitor) {
            check(!closing)
            val id = generation.incrementAndGet()
            queue.clear()
            expected = firstSourceSample
            accepting = true
            queue.add(Job.Start(id, sourceId, segmentId, firstSourceSample))
            monitor.notifyAll()
            return id
        }
    }

    /** Bounded copy; false means producer MUST restart with a new segment. */
    fun offer(samples: FloatArray, firstSourceSample: Long, length: Int = samples.size): Boolean {
        require(length in 0..samples.size && firstSourceSample >= 0)
        if (length > MAX_BLOCK_SAMPLES) return overflow("block exceeds 4096 samples")
        // Reject malformed values atomically, before copying/publishing a prefix.
        for (i in 0 until length) require(
            samples[i].isFinite() && kotlin.math.abs(samples[i]) <= 16f
        )
        synchronized(monitor) {
            if (closing || !accepting) return false
            if (firstSourceSample != expected) return failLocked("source discontinuity")
            if (queue.size >= MAX_PENDING_CHUNKS) {
                PcmWork.rds.inputDrops.incrementAndGet()
                return failLocked("RDS worker queue overflow")
            }
            val next = Math.addExact(firstSourceSample, length.toLong())
            queue.add(Job.Data(generation.get(), firstSourceSample, samples.copyOf(length)))
            expected = next
            monitor.notifyAll()
            return true
        }
    }

    fun stop() {
        synchronized(monitor) { if (!closing) failLocked("stopped") }
    }

    private fun overflow(reason: String): Boolean = synchronized(monitor) { failLocked(reason) }

    private fun failLocked(reason: String): Boolean {
        val epoch = generation.incrementAndGet()
        accepting = false
        expected = null
        queue.clear()
        // Deliver clearing on worker, never in producer/RF callback.
        queue.add(Job.Start(epoch, "RDS-invalidated", reason, 0))
        monitor.notifyAll()
        return false
    }

    private fun runDecoder() {
        var pipeline: RdsMpxPipeline? = null
        var processingEpoch = 0L
        var nextProgressAt = 256000L
        try {
            while (true) {
                val job: Job =
                    synchronized(monitor) {
                        while (queue.isEmpty() && !closing) {
                            try {
                                monitor.wait()
                            } catch (_: InterruptedException) {
                                if (closing) return
                            }
                        }
                        if (closing) return
                        inFlight++
                        queue.removeFirst()
                    }
                try {
                    if (job.epoch != generation.get()) continue
                    when (job) {
                        is Job.Start -> {
                            pipeline?.close()
                            pipeline = null
                            processingEpoch = job.epoch
                            nextProgressAt = 256000L
                            if (job.source == "RDS-invalidated")
                                publish(RdsWorkerResult.Clear(job.epoch, job.segment))
                            else {
                                publish(RdsWorkerResult.Clear(job.epoch, "new segment"))
                                pipeline = RdsMpxPipeline { event ->
                                    if (generation.get() == processingEpoch)
                                        publish(RdsWorkerResult.Decoded(processingEpoch, event))
                                }
                                pipeline.start(job.source, job.segment, job.first)
                            }
                        }
                        is Job.Data ->
                            if (job.epoch == processingEpoch) {
                                PcmWork.rds.measure { pipeline?.accept(job.buffer, job.first) }
                                val current = pipeline
                                if (
                                    current != null && current.receivedMpxSamples >= nextProgressAt
                                ) {
                                    publish(RdsWorkerResult.Progress(job.epoch, current.metrics))
                                    nextProgressAt =
                                        ((current.receivedMpxSamples / 256000L) + 1) * 256000L
                                }
                            }
                    }
                } catch (_: Exception) {
                    // Malformed source/callback cannot propagate into audio/USB worker.
                    synchronized(monitor) {
                        if (job.epoch == generation.get()) failLocked("RDS decode failure")
                    }
                } finally {
                    synchronized(monitor) { inFlight-- }
                }
            }
        } finally {
            pipeline?.close()
        }
    }

    private fun publish(result: RdsWorkerResult) {
        if (isCurrent(result.epoch))
            try {
                onEvent(result)
            } catch (_: Exception) {
                /* isolated observer */
            }
    }

    override fun close() {
        synchronized(monitor) {
            if (!closing) {
                closing = true
                accepting = false
                queue.clear()
                generation.incrementAndGet()
                monitor.notifyAll()
            }
        }
        worker.interrupt()
        // Never wait for a slow observer or decoder on acquisition path.
    }
}
