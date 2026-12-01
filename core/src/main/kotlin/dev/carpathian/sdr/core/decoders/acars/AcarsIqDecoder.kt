package dev.carpathian.sdr.core.decoders.acars

import dev.carpathian.sdr.core.decoders.*
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class AcarsIqDecoder(
    val plan: AcarsChannelPlan = AviationPresets.EUROPE_ACARS.acarsPlan(),
    runtime: IqWorkerRuntime = object : IqWorkerRuntime {},
    private val frontendFactory: ((AcarsChannelPlan, IqClock) -> AcarsChannelFrontend)? = null,
) : IqPacketDecoder {
    override val id = "acars-multichannel-iq"
    override val telemetry = IqTelemetry(runtime)
    override val maxComplexSamples = AcarsIqEngine.MAX_COMPLEX_SAMPLES

    override fun accepts(rate: Int, center: Long) = plan.accepts(rate, center)

    override fun openWorker(): IqPacketWorker =
        AcarsIqWorker(plan, telemetry = telemetry, frontendFactory = frontendFactory)
}

/**
 * One worker for the entire simultaneously captured channel set, with isolated modem states.
 * Serialized producer. Queue overflow resets EVERY channel, without growing/restarting the queue.
 */
class AcarsIqWorker(
    val plan: AcarsChannelPlan,
    capacity: Int = 8,
    val telemetry: IqTelemetry = IqTelemetry(),
    private val beforePublish: ((List<PacketOutput>) -> Unit)? = null,
    private val frontendFactory: ((AcarsChannelPlan, IqClock) -> AcarsChannelFrontend)? = null,
) : IqPacketWorker {
    init {
        require(capacity in 2..32)
    }

    private class Block {
        val iq = ByteArray(AcarsIqEngine.MAX_COMPLEX_SAMPLES * 2)
        var count = 0
        var first = 0L
        var generation = 0L
        var enqueued = 0L
        lateinit var clock: IqClock
    }

    private val lock = Any()
    private val queue = ArrayBlockingQueue<Block>(capacity)
    private val pool = ArrayBlockingQueue<Block>(capacity + 2)
    private val output = ArrayDeque<PacketOutput>()
    private var generation = 0L
    private var source: IqClock? = null
    private var next: Long? = null
    @Volatile private var active = true
    private var finishing = false
    @Volatile
    var terminated = false
        private set

    @Volatile
    override var failure: String? = null
        private set

    @Volatile
    override var droppedBlocks = 0L
        private set

    @Volatile
    override var evictedEvents = 0L
        private set

    override val overflowRecoverySupported = true
    private val meter = telemetry.token()
    private val worker: Thread

    init {
        repeat(capacity + 2) { pool.add(Block()) }
        worker =
            thread(name = "zare-acars-iq", isDaemon = true) {
                val schedulingError =
                    runCatching {
                            Thread.currentThread().priority = Thread.NORM_PRIORITY
                            telemetry.runtime.onThreadStart()
                        }
                        .exceptionOrNull()
                        ?.message
                telemetry.started(meter, capacity, schedulingError)
                val engine = AcarsIqEngine(plan, frontendFactory)
                var seen = -1L
                try {
                    while (active) {
                        val b = queue.poll(20, TimeUnit.MILLISECONDS)
                        if (b == null) {
                            synchronized(lock) {
                                if (active && finishing && queue.isEmpty()) {
                                    if (seen != generation) engine.reset()
                                    engine.finish().forEach(::publish)
                                    active = false
                                }
                            }
                            continue
                        }
                        try {
                            telemetry.queued(meter, queue.size)
                            if (!synchronized(lock) { active && b.generation == generation }) {
                                telemetry.discard(meter, results = 1)
                                continue
                            }
                            val reset = seen != b.generation
                            val started = telemetry.runtime.now()
                            val cpu = telemetry.cpu()
                            val rejected = engine.rejectedCandidates
                            if (reset) {
                                engine.reset()
                                seen = b.generation
                            }
                            val result = engine.process(b.iq, b.count, b.first, b.clock)
                            val ended = telemetry.runtime.now()
                            val cpuEnd = telemetry.cpu()
                            telemetry.processed(
                                meter,
                                b.count,
                                b.clock.sampleRate,
                                ended - started,
                                if (cpu != null && cpuEnd != null) cpuEnd - cpu else null,
                                started - b.enqueued,
                                reset,
                                0,
                                0,
                                0,
                                engine.rejectedCandidates - rejected,
                                result.count { it is PacketOutput.Data }.toLong(),
                            )
                            beforePublish?.invoke(result)
                            synchronized(lock) {
                                if (active && b.generation == generation) result.forEach(::publish)
                                else telemetry.discard(meter, results = 1)
                            }
                        } finally {
                            pool.offer(b)
                        }
                    }
                } catch (e: InterruptedException) {
                    if (active) failure = "Worker interrupted"
                } catch (e: Exception) {
                    failure = (e.javaClass.simpleName + ": " + e.message).take(200)
                } finally {
                    engine.close()
                    synchronized(lock) {
                        active = false
                        recycle()
                    }
                    terminated = true
                }
            }
    }

    private fun publish(event: PacketOutput) {
        if (output.size == 256) {
            output.removeFirst()
            evictedEvents++
        }
        output.addLast(event)
    }

    private fun recycle() {
        var n = 0
        while (true) {
            val b = queue.poll() ?: break
            pool.offer(b)
            n++
        }
        telemetry.discard(meter, queued = n)
        telemetry.queued(meter, queue.size)
    }

    private fun invalidate(reason: String) {
        generation++
        recycle()
        telemetry.discard(meter, outputs = output.size)
        output.clear()
        publish(PacketOutput.Gap(reason.take(200)))
    }

    override fun offer(iq: ByteArray, count: Int, first: Long, source: IqClock): Boolean {
        AcarsIqEngine.validate(plan, iq, count, first, source)
        return synchronized(lock) {
            if (!active || finishing) return@synchronized false
            if (this.source != source || next != first)
                invalidate("ACARS IQ source/segment/clock changed")
            this.source = source
            next = first + count
            val b = pool.poll()
            if (b == null) {
                droppedBlocks++
                invalidate("IQ queue overflow; all ACARS channels reset")
                return@synchronized false
            }
            iq.copyInto(b.iq, endIndex = count * 2)
            b.count = count
            b.first = first
            b.clock = source
            b.generation = generation
            b.enqueued = telemetry.runtime.now()
            if (!queue.offer(b)) {
                pool.offer(b)
                droppedBlocks++
                invalidate("IQ queue overflow; all ACARS channels reset")
                false
            } else {
                telemetry.queued(meter, queue.size)
                true
            }
        }
    }

    fun reset(reason: String) =
        synchronized(lock) {
            if (active && !finishing) {
                invalidate(reason)
                source = null
                next = null
            }
        }

    override fun drain(): List<PacketOutput> =
        synchronized(lock) { output.toList().also { output.clear() } }

    override fun finish() = synchronized(lock) { finishing = true }

    override fun close() =
        synchronized(lock) {
            generation++
            active = false
            recycle()
            telemetry.discard(meter, outputs = output.size)
            output.clear()
            worker.interrupt()
        }

    fun awaitClosed(milliseconds: Long = 1000): Boolean {
        require(milliseconds in 1..5000)
        worker.join(milliseconds)
        return terminated
    }
}
