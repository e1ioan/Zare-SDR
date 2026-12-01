package dev.carpathian.sdr.core.decoders.acars

import dev.carpathian.sdr.core.decoders.*
import dev.carpathian.sdr.core.decoders.PcmWork
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class AcarsPacketDecoder : PacketDecoder {
    override val id = "acars-vhf"

    override fun accepts(rate: Int) = rate in AcarsEngine.RATES

    override fun openWorker(): PacketWorker = AcarsWorker()
}

/**
 * Single serialized producer; bounded copied inputs and mailbox. Control calls never join. The host
 * must retain its own final revision gate after drain().
 */
class AcarsWorker(capacity: Int = 8, private val beforePublish: (() -> Unit)? = null) :
    PacketWorker {
    init {
        require(capacity in 2..32)
    }

    private class Block {
        val pcm = FloatArray(AcarsEngine.MAX_BLOCK_SAMPLES)
        var count = 0
        var first = 0L
        var generation = 0L
        lateinit var clock: PacketClock
    }

    private val lock = Any()
    private val queue = ArrayBlockingQueue<Block>(capacity)
    private val pool = ArrayBlockingQueue<Block>(capacity + 2)
    private val output = ArrayDeque<PacketOutput>()
    private var generation = 0L
    private var source: PacketClock? = null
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
    var evictedEvents = 0L
        private set

    private val worker: Thread

    init {
        repeat(capacity + 2) { pool.add(Block()) }
        worker =
            thread(name = "zare-acars", isDaemon = true) {
                val engine = AcarsEngine()
                var seen = -1L
                try {
                    while (active) {
                        val b = queue.poll(20, TimeUnit.MILLISECONDS)
                        if (b == null) {
                            synchronized(lock) {
                                if (active && finishing && queue.isEmpty()) {
                                    if (seen != generation) engine.reset()
                                    engine.finish().forEach { publish(PacketOutput.Data(it)) }
                                    publish(PacketOutput.End)
                                    active = false
                                }
                            }
                            continue
                        }
                        try {
                            if (!synchronized(lock) { active && b.generation == generation })
                                continue
                            if (seen != b.generation) {
                                engine.reset()
                                seen = b.generation
                            }
                            val reports =
                                PcmWork.acars.measure {
                                    engine.process(b.pcm, b.count, b.first, b.clock)
                                }
                            beforePublish?.invoke()
                            synchronized(lock) {
                                if (active && b.generation == generation)
                                    reports.forEach { publish(PacketOutput.Data(it)) }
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
                    engine.reset()
                    synchronized(lock) {
                        active = false
                        recycle()
                    }
                    terminated = true
                }
            }
    }

    private fun publish(event: PacketOutput) {
        if (output.size == 128) {
            output.removeFirst()
            evictedEvents++
        }
        output.addLast(event)
    }

    private fun recycle() {
        while (true) pool.offer(queue.poll() ?: break)
    }

    private fun invalidate(reason: String) {
        generation++
        recycle()
        output.clear()
        publish(PacketOutput.Gap(reason.take(200)))
    }

    override fun offer(pcm: FloatArray, count: Int, first: Long, source: PacketClock): Boolean {
        AcarsEngine.validate(pcm, count, first, source)
        return synchronized(lock) {
            if (!active || finishing) return@synchronized false
            if (this.source != source || next != first) invalidate("Source/segment/clock changed")
            this.source = source
            next = first + count
            val b = pool.poll()
            if (b == null) {
                PcmWork.acars.inputDrops.incrementAndGet()
                droppedBlocks++
                invalidate("Input queue overflow")
                return@synchronized false
            }
            pcm.copyInto(b.pcm, endIndex = count)
            b.count = count
            b.first = first
            b.clock = source
            b.generation = generation
            if (!queue.offer(b)) {
                pool.offer(b)
                PcmWork.acars.inputDrops.incrementAndGet()
                droppedBlocks++
                invalidate("Input queue overflow")
                false
            } else true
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
            output.clear()
            worker.interrupt()
        }

    /** Test/off-callback helper only. */
    fun awaitClosed(milliseconds: Long = 1000): Boolean {
        require(milliseconds in 1..5000)
        worker.join(milliseconds)
        return terminated
    }
}
