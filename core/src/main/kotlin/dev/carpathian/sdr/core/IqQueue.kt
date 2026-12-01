package dev.carpathian.sdr.core

import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Fixed-memory SPSC ownership via bounded concurrent queues. Producer may wait briefly for capacity
 * using offerWaiting(). A block belongs to the consumer until release(). Each block carries the
 * channel offset that applies to its samples, and an optional discontinuity marker (hardware
 * retune) that the consumer handles in stream order.
 */
class IqQueue(capacity: Int = 6, private val blockBytes: Int = 32768) {
    class Block(
        val bytes: ByteArray,
        var count: Int = 0,
        var offsetHz: Int = 0,
        var discontinuity: Boolean = false,
        var receiver: ReceiverSettings = ReceiverSettings.DEFAULT,
        var sourceEpoch: Long = 0,
        var packetEpoch: Long = 0,
        var acarsEpoch: Long = 0,
    )

    private val free = ArrayBlockingQueue<Block>(capacity + 2)
    private val full = ArrayBlockingQueue<Block>(capacity)

    init {
        repeat(capacity + 2) { free.add(Block(ByteArray(blockBytes))) }
    }

    val size: Int
        get() = full.size

    private fun fill(
        block: Block,
        bytes: ByteArray,
        count: Int,
        offsetHz: Int,
        discontinuity: Boolean,
        receiver: ReceiverSettings,
        sourceEpoch: Long,
        packetEpoch: Long,
        acarsEpoch: Long,
    ) {
        bytes.copyInto(block.bytes, 0, 0, count)
        block.count = count
        block.offsetHz = offsetHz
        block.discontinuity = discontinuity
        block.receiver = receiver
        block.sourceEpoch = sourceEpoch
        block.packetEpoch = packetEpoch
        block.acarsEpoch = acarsEpoch
    }

    fun offer(
        bytes: ByteArray,
        count: Int,
        offsetHz: Int = 0,
        discontinuity: Boolean = false,
        receiver: ReceiverSettings = ReceiverSettings.DEFAULT,
        sourceEpoch: Long = 0,
        packetEpoch: Long = 0,
        acarsEpoch: Long = 0,
    ): Boolean {
        require(count in 0..blockBytes && count <= bytes.size && count % 2 == 0)
        val block = free.poll() ?: return false
        fill(
            block,
            bytes,
            count,
            offsetHz,
            discontinuity,
            receiver,
            sourceEpoch,
            packetEpoch,
            acarsEpoch,
        )
        if (full.offer(block)) return true
        check(free.offer(block))
        return false
    }

    /**
     * Backpressure for bursty TCP delivery; bounded wait with cancellation. No block is dropped or
     * replaced when a consumer is catching up.
     */
    fun offerWaiting(
        bytes: ByteArray,
        count: Int,
        timeoutMs: Long = 500,
        offsetHz: Int = 0,
        discontinuity: Boolean = false,
        receiver: ReceiverSettings = ReceiverSettings.DEFAULT,
        sourceEpoch: Long = 0,
        packetEpoch: Long = 0,
        acarsEpoch: Long = 0,
        active: () -> Boolean = { true },
    ): Boolean {
        require(count in 0..blockBytes && count <= bytes.size && count % 2 == 0)
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        val block = free.poll() ?: return false
        var queued = false
        try {
            fill(
                block,
                bytes,
                count,
                offsetHz,
                discontinuity,
                receiver,
                sourceEpoch,
                packetEpoch,
                acarsEpoch,
            )
            while (active()) {
                val remaining = deadline - System.nanoTime()
                if (remaining <= 0) return false
                if (
                    full.offer(
                        block,
                        minOf(remaining, TimeUnit.MILLISECONDS.toNanos(10)),
                        TimeUnit.NANOSECONDS,
                    )
                ) {
                    queued = true
                    return true
                }
            }
            return false
        } finally {
            if (!queued) check(free.offer(block))
        }
    }

    data class LiveDrop(val blocks: Int = 0, val complexSamples: Long = 0)

    /**
     * Nonblocking live-only catch-up. Never touches a consumer-owned block. Evict queued audio IQ
     * on saturation, attach an ordered discontinuity to the newest block, and finish any continuous
     * recording BEFORE publication. Replay/TCP retain offerWaiting and their no-loss backpressure
     * contract.
     */
    fun offerLive(
        bytes: ByteArray,
        count: Int,
        offsetHz: Int = 0,
        discontinuity: Boolean = false,
        receiver: ReceiverSettings = ReceiverSettings.DEFAULT,
        sourceEpoch: Long = 0,
        packetEpoch: Long = 0,
        acarsEpoch: Long = 0,
        onDiscard: (LiveDrop) -> Unit = {},
    ): LiveDrop {
        require(count in 0..blockBytes && count <= bytes.size && count % 2 == 0)
        val block = checkNotNull(free.poll()) { "Live audio consumer retained too many blocks" }
        fill(
            block,
            bytes,
            count,
            offsetHz,
            discontinuity,
            receiver,
            sourceEpoch,
            packetEpoch,
            acarsEpoch,
        )
        if (full.offer(block)) return LiveDrop()
        var n = 0
        var lost = 0L
        while (true) {
            val old = full.poll() ?: break
            n++
            lost += old.count / 2
            check(free.offer(old))
        }
        val dropped = LiveDrop(n, lost)
        try {
            if (n > 0) onDiscard(dropped)
        } catch (e: Throwable) {
            check(free.offer(block))
            throw e
        }
        block.discontinuity = discontinuity || n > 0
        check(full.offer(block))
        return dropped
    }

    fun take(timeoutMs: Long = 50): Block? = full.poll(timeoutMs, TimeUnit.MILLISECONDS)

    fun release(block: Block) {
        check(free.offer(block)) { "IQ block released twice" }
    }
}
