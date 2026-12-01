package dev.carpathian.sdr.core.decoders.ais

import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*

class AisWorkerTest {
    private val source = AisIqSource("live", "one", 1024000, 162000000)

    @Test
    fun actualInflightDecodedMessageCannotPublishAfterRetune() {
        val first = AisTestData.events().first().observedSample
        val gate = (first / 16384 + 1).toInt()
        val calls = AtomicInteger()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val w =
            AisIqWorker(16) {
                if (calls.incrementAndGet() == gate) {
                    entered.countDown()
                    release.await(3, TimeUnit.SECONDS)
                }
            }
        val data = AisTestData.raw("dual-1024000")
        repeat(gate) { i ->
            val block = data.copyOfRange(i * 32768, (i + 1) * 32768)
            assertTrue(w.offer(block, 16384, i * 16384L, source))
        }
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        w.reset("Retune")
        assertEquals("Retune", assertIs<AisEvent.Gap>(w.drain().single()).reason)
        release.countDown()
        w.finish()
        assertTrue(w.awaitClosed())
        assertTrue(w.drain().none { it is AisEvent.Message })
    }

    @Test
    fun borrowedCu8CopiedBeforeReturning() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val calls = AtomicInteger()
        val w =
            AisIqWorker(16) {
                if (calls.incrementAndGet() == 1) {
                    entered.countDown()
                    release.await(3, TimeUnit.SECONDS)
                }
            }
        val data = AisTestData.raw("dual-1024000")
        repeat(13) { i ->
            val block = data.copyOfRange(i * 32768, (i + 1) * 32768)
            assertTrue(w.offer(block, 16384, i * 16384L, source))
            block.fill(0)
            if (i == 0) assertTrue(entered.await(2, TimeUnit.SECONDS))
        }
        release.countDown()
        w.finish()
        assertTrue(w.awaitClosed())
        assertNull(w.failure)
        assertEquals(2, w.drain().filterIsInstance<AisEvent.Message>().size)
    }

    @Test
    fun overflowIsExplicitAndProducerNeverWaitsForSpace() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val w =
            AisIqWorker(2) {
                entered.countDown()
                release.await(3, TimeUnit.SECONDS)
            }
        val iq = ByteArray(32768) { 128.toByte() }
        w.offer(iq, 16384, 0, source)
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        val start = System.nanoTime()
        repeat(30) { w.offer(iq, 16384, (it + 1) * 16384L, source) }
        assertTrue((System.nanoTime() - start) / 1e6 < 500)
        assertTrue(w.droppedBlocks > 0)
        assertTrue(w.drain().filterIsInstance<AisEvent.Gap>().any { it.reason == "Queue overflow" })
        release.countDown()
        w.close()
        assertTrue(w.awaitClosed())
    }

    @Test
    fun failureIsolationCancellationAndInvalidBlockAtomicity() {
        val bad = AisIqWorker { throw AssertionError("Injected plugin failure") }
        val good = AisIqWorker()
        val iq = ByteArray(512) { 128.toByte() }
        bad.offer(iq, 256, 0, source)
        assertTrue(bad.awaitClosed())
        assertNotNull(bad.failure)
        assertFailsWith<IllegalArgumentException> { good.offer(iq, 257, 0, source) }
        good.offer(iq, 256, 0, source)
        good.finish()
        assertTrue(good.awaitClosed())
        assertNull(good.failure)
        assertIs<AisEvent.End>(good.drain().last())
        val w = AisIqWorker()
        val start = System.nanoTime()
        w.close()
        assertTrue(w.awaitClosed())
        assertFalse(w.offer(iq, 256, 0, source))
        println("AIS cooperative host cancellation ms=${(System.nanoTime()-start)/1e6}")
    }

    @Test
    fun sustainedWorkerNoInputDropsAndBoundedOutputEviction() {
        // OFFLINE producer waits; LIVE callers must never wait/retry for queue capacity.
        val done = Semaphore(0)
        val w = AisIqWorker(4) { done.release() }
        val data = AisTestData.raw("dual-1024000")
        val block = ByteArray(32768)
        var tick = 0L
        val start = System.nanoTime()
        repeat(16) {
            var p = 0
            while (p < data.size / 2) {
                val n = minOf(16384, data.size / 2 - p)
                data.copyInto(block, 0, p * 2, (p + n) * 2)
                assertTrue(w.offer(block, n, tick, source))
                assertTrue(done.tryAcquire(2, TimeUnit.SECONDS))
                tick += n
                p += n
            }
        }
        w.finish()
        assertTrue(w.awaitClosed())
        assertNull(w.failure)
        assertEquals(0, w.droppedBlocks)
        val events = w.drain()
        assertEquals(256, events.size)
        assertTrue(w.evictedEvents > 0)
        println(
            "AIS worker host: sourceSeconds=${tick/1024000.0} wallSeconds=${(System.nanoTime()-start)/1e9} drops=${w.droppedBlocks} evictions=${w.evictedEvents} output=${events.size} queueBlocks=4"
        )
    }
}
