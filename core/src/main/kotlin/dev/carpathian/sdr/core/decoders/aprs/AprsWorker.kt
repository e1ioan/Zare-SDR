package dev.carpathian.sdr.core.decoders.aprs

import dev.carpathian.sdr.core.decoders.PcmWork
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Temporary typed packet adapter pending a COMMON v3 host. No app integration. One serialized
 * producer. Copy borrowed input, bounded pool/queue/mailbox, source-reset generation checked again
 * while publishing. Control never joins. All processing (including optional test hook) runs outside
 * publication lock.
 */
class AprsWorker(private val capacity: Int = 8, private val beforePublish: (() -> Unit)? = null) :
    AutoCloseable {
    init {
        require(capacity in 2..64)
    }

    private class Block {
        val pcm = FloatArray(AprsEngine.MAX_BLOCK_SAMPLES)
        var count = 0
        var first = 0L
        var generation = 0L
        lateinit var source: PacketSource
        var gap: String? = null
    }

    private val pool = ArrayBlockingQueue<Block>(capacity + 2)
    private val queue = ArrayBlockingQueue<Block>(capacity)
    private val lock = Any()
    private val mailbox = ArrayDeque<AprsEvent>()
    private var generation = 0L
    private var gap: String? = "Start"
    private var offeredSource: PacketSource? = null
    private var offeredNext: Long? = null
    @Volatile private var active = true
    @Volatile private var finishing = false
    @Volatile
    var terminated = false
        private set

    @Volatile
    var failure: String? = null
        private set

    var droppedBlocks = 0L
        private set

    var evictedEvents = 0L
        private set

    private val worker: Thread

    init {
        repeat(capacity + 2) { pool.add(Block()) }
        worker =
            thread(name = "zare-aprs", isDaemon = true) {
                val engine = AprsEngine()
                var seenGeneration = -1L
                try {
                    while (active) {
                        val b = queue.poll(20, TimeUnit.MILLISECONDS)
                        if (b == null) {
                            synchronized(lock) {
                                if (finishing && queue.isEmpty() && active) {
                                    if (seenGeneration != generation)
                                        publish(engine.reset(gap ?: "Reset"))
                                    val end = engine.finish()
                                    publish(end)
                                    active = false
                                }
                            }
                            continue
                        }
                        try {
                            val current =
                                synchronized(lock) { active && b.generation == generation }
                            if (!current) continue
                            val output = ArrayList<AprsEvent>()
                            if (seenGeneration != b.generation) {
                                output.add(engine.reset(b.gap ?: "Queue/source reset"))
                                seenGeneration = b.generation
                            }
                            output.addAll(
                                PcmWork.aprs.measure {
                                    engine.process(b.pcm, b.count, b.first, b.source, b.gap)
                                }
                            )
                            beforePublish?.invoke()
                            synchronized(lock) {
                                if (active && generation == b.generation) output.forEach(::publish)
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

    private fun publish(event: AprsEvent) {
        if (mailbox.size == 256) {
            mailbox.removeFirst()
            evictedEvents++
        }
        mailbox.addLast(event)
    }

    private fun recycleQueued() {
        while (true) pool.offer(queue.poll() ?: break)
    }

    /** false = drop/closed. Invalid input throws before touching session state. */
    fun offer(
        pcm: FloatArray,
        count: Int,
        first: Long,
        source: PacketSource,
        discontinuity: String? = null,
    ): Boolean {
        AprsEngine.validate(pcm, count, first, source)
        return synchronized(lock) {
            if (!active || finishing) return@synchronized false
            if (discontinuity != null || offeredSource != source || offeredNext != first)
                invalidate(discontinuity ?: "Source/segment/clock changed")
            offeredSource = source
            offeredNext = first + count
            val b = pool.poll()
            if (b == null) {
                PcmWork.aprs.inputDrops.incrementAndGet()
                droppedBlocks++
                invalidate("Queue overflow")
                return@synchronized false
            }
            pcm.copyInto(b.pcm, endIndex = count)
            b.count = count
            b.first = first
            b.source = source
            b.generation = generation
            b.gap = gap
            if (!queue.offer(b)) {
                pool.offer(b)
                PcmWork.aprs.inputDrops.incrementAndGet()
                droppedBlocks++
                invalidate("Queue overflow")
                false
            } else {
                gap = null
                true
            }
        }
    }

    private fun invalidate(reason: String) {
        generation++
        gap = reason.take(200)
        recycleQueued()
        mailbox.clear()
        publish(AprsEvent.Gap(null, null, reason.take(200)))
    }

    fun reset(reason: String) = synchronized(lock) { if (active && !finishing) invalidate(reason) }

    fun drain(): List<AprsEvent> = synchronized(lock) { mailbox.toList().also { mailbox.clear() } }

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
