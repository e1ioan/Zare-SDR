package dev.carpathian.sdr.core.decoders.ais

import dev.carpathian.sdr.core.decoders.IqTelemetry
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Standalone bounded IQ worker pending a common versioned IQ host. NOT a PCM v3 worker. One
 * serialized producer. Copy borrowed input, bounded pool/queue/mailbox, source-reset generation
 * checked again while publishing. Control never joins. All processing (including optional test
 * hook) runs outside publication lock.
 */
class AisIqWorker(
    private val capacity: Int = 8,
    val telemetry: IqTelemetry = IqTelemetry(),
    private val frontendFactory: ((AisIqSource) -> AisDemodulator?)? = null,
    private val beforePublish: (() -> Unit)? = null,
) : AutoCloseable {
    init {
        require(capacity in 2..64)
    }

    private class Block {
        val iq = ByteArray(AisIqEngine.MAX_COMPLEX_SAMPLES * 2)
        var count = 0
        var first = 0L
        var generation = 0L
        lateinit var source: AisIqSource
        var gap: String? = null
        var enqueuedNanos = 0L
    }

    private val pool = ArrayBlockingQueue<Block>(capacity + 2)
    private val queue = ArrayBlockingQueue<Block>(capacity)
    private val lock = Any()
    private val mailbox = ArrayDeque<AisEvent>()
    private var generation = 0L
    private var gap: String? = "Start"
    private var offeredSource: AisIqSource? = null
    private var offeredNext: Long? = null
    @Volatile private var active = true
    @Volatile private var finishing = false
    @Volatile
    var terminated = false
        private set

    @Volatile
    var failure: String? = null
        private set

    @Volatile
    var droppedBlocks = 0L
        private set

    @Volatile
    var evictedEvents = 0L
        private set

    private val meterEpoch = telemetry.token()
    private val worker: Thread

    init {
        repeat(capacity + 2) { pool.add(Block()) }
        worker =
            thread(name = "zare-ais", isDaemon = true) {
                val schedulingError =
                    runCatching {
                            Thread.currentThread().priority = Thread.NORM_PRIORITY
                            telemetry.runtime.onThreadStart()
                        }
                        .exceptionOrNull()
                        ?.message
                telemetry.started(meterEpoch, capacity, schedulingError)
                val engine = AisIqEngine(frontendFactory)
                var seenGeneration = -1L
                try {
                    while (active) {
                        val b = queue.poll(20, TimeUnit.MILLISECONDS)
                        if (b == null) {
                            val ending =
                                synchronized(lock) {
                                    if (finishing && queue.isEmpty() && active) generation else null
                                }
                            if (ending != null) {
                                val output = ArrayList<AisEvent>()
                                if (seenGeneration != ending) {
                                    output.add(engine.reset(gap ?: "Reset"))
                                    seenGeneration = ending
                                }
                                // Burst recovery can be expensive. Do not hold the producer/control
                                // lock while draining the finite DSP tail; recheck its generation.
                                val tailStart = telemetry.runtime.now()
                                val tailCpu = telemetry.cpu()
                                output.addAll(engine.finishRecovery())
                                val tailCpuEnd = telemetry.cpu()
                                telemetry.completedTail(
                                    meterEpoch,
                                    telemetry.runtime.now() - tailStart,
                                    if (tailCpu != null && tailCpuEnd != null) tailCpuEnd - tailCpu
                                    else null,
                                    output.count { it is AisEvent.Message }.toLong(),
                                )
                                beforePublish?.invoke()
                                synchronized(lock) {
                                    if (
                                        active &&
                                            generation == ending &&
                                            finishing &&
                                            queue.isEmpty()
                                    ) {
                                        output.forEach(::publish)
                                        publish(engine.finish())
                                        active = false
                                    } else telemetry.discard(meterEpoch, results = 1)
                                }
                            }
                            continue
                        }
                        try {
                            telemetry.queued(meterEpoch, queue.size)
                            val current =
                                synchronized(lock) { active && b.generation == generation }
                            if (!current) {
                                telemetry.discard(meterEpoch, results = 1)
                                continue
                            }
                            val started = telemetry.runtime.now()
                            val cpu = telemetry.cpu()
                            val crcBefore = engine.crcFailures
                            val output = ArrayList<AisEvent>()
                            if (seenGeneration != b.generation) {
                                output.add(engine.reset(b.gap ?: "Queue/source reset"))
                                seenGeneration = b.generation
                            }
                            output.addAll(engine.process(b.iq, b.count, b.first, b.source, b.gap))
                            val elapsed = telemetry.runtime.now() - started
                            val cpuEnd = telemetry.cpu()
                            telemetry.processed(
                                meterEpoch,
                                b.count,
                                b.source.sampleRate,
                                elapsed,
                                if (cpu != null && cpuEnd != null) cpuEnd - cpu else null,
                                started - b.enqueuedNanos,
                                output.any { it is AisEvent.Gap },
                                engine.crcFailures - crcBefore,
                                0,
                                0,
                                0,
                                output.count { it is AisEvent.Message }.toLong(),
                            )
                            beforePublish?.invoke()
                            synchronized(lock) {
                                if (active && generation == b.generation) output.forEach(::publish)
                                else telemetry.discard(meterEpoch, results = 1)
                            }
                        } finally {
                            pool.offer(b)
                        }
                    }
                } catch (e: InterruptedException) {
                    if (active) failure = "Worker interrupted"
                } catch (e: Throwable) {
                    failure = (e.javaClass.simpleName + ": " + e.message).take(200)
                } finally {
                    engine.close()
                    synchronized(lock) {
                        active = false
                        recycleQueued()
                    }
                    terminated = true
                }
            }
    }

    private fun publish(event: AisEvent) {
        if (mailbox.size == 256) {
            mailbox.removeFirst()
            evictedEvents++
        }
        mailbox.addLast(event)
    }

    private fun recycleQueued() {
        var n = 0
        while (true) {
            val b = queue.poll() ?: break
            pool.offer(b)
            n++
        }
        telemetry.discard(meterEpoch, queued = n)
        telemetry.queued(meterEpoch, queue.size)
    }

    /** false = drop/closed. Invalid input throws before touching session state. */
    fun offer(
        iq: ByteArray,
        count: Int,
        first: Long,
        source: AisIqSource,
        discontinuity: String? = null,
    ): Boolean {
        AisIqEngine.validate(iq, count, first, source)
        return synchronized(lock) {
            if (!active || finishing) return@synchronized false
            if (discontinuity != null || offeredSource != source || offeredNext != first)
                invalidate(discontinuity ?: "Source/segment/clock changed")
            offeredSource = source
            offeredNext = first + count
            val b = pool.poll()
            if (b == null) {
                droppedBlocks++
                invalidate("Queue overflow")
                return@synchronized false
            }
            iq.copyInto(b.iq, endIndex = count * 2)
            b.count = count
            b.first = first
            b.source = source
            b.generation = generation
            b.gap = gap
            b.enqueuedNanos = telemetry.runtime.now()
            if (!queue.offer(b)) {
                pool.offer(b)
                droppedBlocks++
                invalidate("Queue overflow")
                false
            } else {
                telemetry.queued(meterEpoch, queue.size)
                gap = null
                true
            }
        }
    }

    private fun invalidate(reason: String) {
        generation++
        gap = reason.take(200)
        recycleQueued()
        telemetry.discard(meterEpoch, outputs = mailbox.size)
        mailbox.clear()
        publish(AisEvent.Gap(null, null, reason.take(200)))
    }

    fun reset(reason: String) = synchronized(lock) { if (active && !finishing) invalidate(reason) }

    fun drain(): List<AisEvent> = synchronized(lock) { mailbox.toList().also { mailbox.clear() } }

    fun finish() = synchronized(lock) { finishing = true }

    override fun close() =
        synchronized(lock) {
            if (active) {
                active = false
                invalidate("Cancelled")
                worker.interrupt()
            }
        }

    fun awaitClosed(milliseconds: Long = 1000): Boolean {
        require(milliseconds in 0..5000)
        if (milliseconds > 0) worker.join(milliseconds)
        return terminated
    }
}
