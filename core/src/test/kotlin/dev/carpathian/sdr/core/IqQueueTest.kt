package dev.carpathian.sdr.core

import kotlin.test.*
import org.junit.Test

class IqQueueTest {
    @Test
    fun boundedQueueCopiesAndRecyclesWithoutOverwritingConsumer() {
        val q = IqQueue(2, 8)
        val input = byteArrayOf(1, 2, 3, 4)
        assertTrue(q.offer(input, 4))
        input[0] = 9
        assertTrue(q.offer(input, 4))
        assertFalse(q.offer(input, 4))
        val first = q.take(1)!!
        assertEquals(4, first.count)
        assertEquals(1, first.bytes[0].toInt())
        assertTrue(q.offer(input, 4))
        assertEquals(1, first.bytes[0].toInt())
        q.release(first)
        repeat(2) {
            val b = q.take(1)!!
            assertEquals(9, b.bytes[0].toInt())
            q.release(b)
        }
        assertNull(q.take(1))
        assertTrue(q.offer(input, 4))
    }

    @Test
    fun burstWaitsForConsumerAndPreservesEveryBlock() {
        val q = IqQueue(2, 8)
        val received = java.util.Collections.synchronizedList(mutableListOf<Int>())
        val consumer =
            kotlin.concurrent.thread {
                Thread.sleep(40) // TCP burst arrives before the worker is scheduled.
                repeat(50) {
                    val block = q.take(2000)!!
                    received.add(block.bytes[0].toInt())
                    Thread.sleep(2)
                    q.release(block)
                }
            }
        repeat(50) { assertTrue(q.offerWaiting(byteArrayOf(it.toByte(), 0), 2, 1000)) }
        consumer.join(3000)
        assertFalse(consumer.isAlive)
        assertEquals((0 until 50).toList(), received)
    }

    @Test
    fun timeoutAndCancellationRecycleProducerBlock() {
        val q = IqQueue(1, 8)
        assertTrue(q.offer(byteArrayOf(1, 0), 2))
        repeat(20) { assertFalse(q.offerWaiting(byteArrayOf(2, 0), 2, 1)) }
        assertFalse(q.offerWaiting(byteArrayOf(3, 0), 2, 1000) { false })
        val b = q.take(1)!!
        assertEquals(1, b.bytes[0].toInt())
        q.release(b)
        assertTrue(q.offerWaiting(byteArrayOf(4, 0), 2))
        val last = q.take(1)!!
        assertEquals(4, last.bytes[0].toInt())
        q.release(last)
    }

    @Test
    fun blocksCarryOffsetAndRetuneMarkerInStreamOrder() {
        val q = IqQueue(3, 8)
        assertTrue(q.offer(byteArrayOf(1, 0), 2, offsetHz = -200_000))
        assertTrue(q.offerWaiting(ByteArray(0), 0, offsetHz = 0, discontinuity = true))
        assertTrue(q.offer(byteArrayOf(2, 0), 2, offsetHz = 150_000))
        val a = q.take(1)!!
        assertEquals(-200_000, a.offsetHz)
        assertFalse(a.discontinuity)
        q.release(a)
        val b = q.take(1)!!
        assertEquals(0, b.count)
        assertTrue(b.discontinuity)
        q.release(b)
        // Recycled blocks must not keep a stale marker or offset.
        val c = q.take(1)!!
        assertEquals(150_000, c.offsetHz)
        assertFalse(c.discontinuity)
        q.release(c)
        repeat(5) {
            assertTrue(q.offer(byteArrayOf(3, 0), 2))
            val d = q.take(1)!!
            assertFalse(d.discontinuity)
            assertEquals(0, d.offsetHz)
            q.release(d)
        }
    }

    @Test
    fun rejectsPartialIqAndOversizedBlocks() {
        val q = IqQueue(2, 8)
        assertFailsWith<IllegalArgumentException> { q.offer(ByteArray(8), 3) }
        assertFailsWith<IllegalArgumentException> { q.offer(ByteArray(10), 10) }
    }

    @Test
    fun queuedSourceGenerationIsPreservedAcrossRetuneAndBlockReuse() {
        val q = IqQueue(2)
        assertTrue(q.offer(byteArrayOf(1, 0), 2, sourceEpoch = 123))
        assertTrue(q.offerWaiting(byteArrayOf(2, 0), 2, sourceEpoch = 124))
        val old = q.take(1)!!
        val next = q.take(1)!!
        assertEquals(123L, old.sourceEpoch)
        assertEquals(124L, next.sourceEpoch)
        q.release(old)
        q.release(next)
        assertTrue(q.offer(byteArrayOf(3, 0), 2))
        val reused = q.take(1)!!
        assertEquals(0L, reused.sourceEpoch)
        q.release(reused)
    }
}
