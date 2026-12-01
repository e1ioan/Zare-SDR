package dev.carpathian.sdr.core.decoders.aprs

import dev.carpathian.sdr.core.WavPcmReader
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.*

class AprsWorkerTest {
    private val source = PacketSource("live", "s1", 64000)

    @Test
    fun resetSuppressesAnOldInflightPublication() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val worker = AprsWorker {
            entered.countDown()
            release.await(3, TimeUnit.SECONDS)
        }
        assertTrue(worker.offer(FloatArray(2048), 2048, 0, source))
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        worker.reset("Retune")
        val reset = worker.drain()
        assertEquals("Retune", assertIs<AprsEvent.Gap>(reset.single()).reason)
        release.countDown()
        worker.finish()
        assertTrue(worker.awaitClosed())
        assertTrue(
            worker.drain().none {
                it is AprsEvent.Packet || it is AprsEvent.Gap && it.next == source
            }
        )
    }

    @Test
    fun overflowIsExplicitBoundedAndDoesNotBlockProducer() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val worker =
            AprsWorker(2) {
                entered.countDown()
                release.await(3, TimeUnit.SECONDS)
            }
        worker.offer(FloatArray(8192), 8192, 0, source)
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        val start = System.nanoTime()
        repeat(30) { i -> worker.offer(FloatArray(8192), 8192, (i + 1) * 8192L, source) }
        assertTrue((System.nanoTime() - start) / 1e6 < 500)
        assertTrue(worker.droppedBlocks > 0)
        assertTrue(
            worker.drain().filterIsInstance<AprsEvent.Gap>().any { it.reason == "Queue overflow" }
        )
        release.countDown()
        worker.close()
        assertTrue(worker.awaitClosed())
        assertFalse(worker.offer(floatArrayOf(0f), 1, 0, source))
    }

    @Test
    fun cancellationAndFailureAreIsolated() {
        val bad = AprsWorker { throw IllegalStateException("test failure") }
        val good = AprsWorker()
        bad.offer(FloatArray(256), 256, 0, source)
        assertTrue(bad.awaitClosed())
        assertNotNull(bad.failure)
        assertTrue(good.offer(FloatArray(256), 256, 0, source))
        good.finish()
        assertTrue(good.awaitClosed())
        assertNull(good.failure)
        assertIs<AprsEvent.End>(good.drain().last())
        val cancel = AprsWorker()
        val start = System.nanoTime()
        cancel.close()
        assertTrue(cancel.awaitClosed())
        println("APRS cancellation host latency ms=" + (System.nanoTime() - start) / 1e6)
    }

    @Test
    fun borrowedInputIsCopiedAndMailboxRemainsBounded() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val worker =
            AprsWorker(64) {
                entered.countDown()
                release.await(3, TimeUnit.SECONDS)
            }
        worker.offer(floatArrayOf(0f), 1, 0, source)
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        var nExpected = 0
        WavPcmReader(File("src/test/resources/decoders/aprs/direwolf-64000.wav")).use { r ->
            val pcm = FloatArray(2048)
            // A short first burst fits the bounded queue while worker is paused.
            while (r.positionFrames < 64000 && r.positionFrames < r.info.frames) {
                val first = r.positionFrames
                val n = r.read(pcm)
                assertTrue(worker.offer(pcm, n, first + 1, source))
                pcm.fill(Float.NaN)
                nExpected++
            }
        }
        release.countDown()
        worker.finish()
        assertTrue(worker.awaitClosed())
        assertNull(worker.failure)
        val output = worker.drain()
        assertTrue(output.size <= 256)
        assertEquals(0, worker.droppedBlocks)
        assertEquals(1, output.filterIsInstance<AprsEvent.Packet>().size)
        assertTrue(nExpected > 0)
    }

    @Test
    fun outputMailboxEvictionAndSustainedWorkerThroughput() {
        // Offline producer waits for processing; LIVE producers must never do this.
        val done = java.util.concurrent.Semaphore(0)
        val worker = AprsWorker(4) { done.release() }
        var tick = 0L
        val start = System.nanoTime()
        repeat(40) {
            WavPcmReader(File("src/test/resources/decoders/aprs/direwolf-64000.wav")).use { r ->
                val pcm = FloatArray(2048)
                while (true) {
                    val n = r.read(pcm)
                    if (n == 0) break
                    assertTrue(worker.offer(pcm, n, tick, source))
                    tick += n
                    assertTrue(done.tryAcquire(2, TimeUnit.SECONDS))
                }
            }
        }
        worker.finish()
        assertTrue(worker.awaitClosed())
        assertNull(worker.failure)
        val output = worker.drain()
        assertEquals(256, output.size)
        assertTrue(worker.evictedEvents > 0)
        assertEquals(0, worker.droppedBlocks)
        println(
            "APRS worker host: sourceSeconds=${tick/64000.0} wallSeconds=${(System.nanoTime()-start)/1e9} drops=${worker.droppedBlocks} evictedEvents=${worker.evictedEvents} mailbox=${output.size} queueBlocks=4"
        )
    }
}
