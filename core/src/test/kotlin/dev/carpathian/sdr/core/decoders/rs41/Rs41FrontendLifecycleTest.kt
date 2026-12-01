package dev.carpathian.sdr.core.decoders.rs41

import dev.carpathian.sdr.core.decoders.*
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*
import org.junit.Test

class Rs41FrontendLifecycleTest {
    private val clock = IqClock("resource-test", "0", 1024000, 402000000)

    @Test
    fun ownsFrontendAcrossGapsSourceChangesFinishAndInvalidInput() {
        var created = 0
        var closed = 0
        val engine = Rs41IqEngine { source ->
            created++
            val delegate = PortableRs41Frontend(source.sampleRate)
            object : Rs41Frontend {
                override fun process(iq: ByteArray, count: Int) = delegate.process(iq, count)

                override fun close() {
                    closed++
                    delegate.close()
                }
            }
        }
        engine.process(ByteArray(64), 32, 0, clock)
        assertEquals(1, created)
        assertEquals(0, closed)
        assertFailsWith<IllegalArgumentException> { engine.process(ByteArray(2), 32, 32, clock) }
        assertEquals(0, closed)
        engine.process(ByteArray(64), 32, 64, clock)
        assertEquals(2, created)
        assertEquals(1, closed)
        engine.process(ByteArray(64), 32, 96, clock.copy(segmentId = "1"))
        assertEquals(3, created)
        assertEquals(2, closed)
        engine.finish()
        assertEquals(3, closed)
        engine.close()
        assertEquals(3, closed)
    }

    @Test
    fun pooledBatchRejectsInvalidGridAndValuesBeforeChangingClock() {
        val empty = Rs41DemodulatedBatch(DoubleArray(0), IntArray(0))
        Rs41IqEngine().use { engine ->
            assertIs<Rs41Event.Gap>(engine.processDemodulated(empty, 31, 100, clock).single())

            fun sample(offset: Int, value: Double) =
                Rs41DemodulatedBatch(doubleArrayOf(value), intArrayOf(offset), 1)

            assertFailsWith<IllegalArgumentException> {
                engine.processDemodulated(sample(1, 0.0), 2, 131, clock)
            }
            assertFailsWith<IllegalArgumentException> {
                engine.processDemodulated(sample(0, Double.NaN), 2, 131, clock)
            }
            assertFailsWith<IllegalArgumentException> {
                engine.processDemodulated(empty, 32, 0, clock.copy(segmentId = "other"))
            }
            assertTrue(engine.processDemodulated(sample(0, 0.0), 2, 131, clock).isEmpty())
            val end = assertIs<Rs41Event.End>(engine.finish().single())
            assertEquals(clock, end.source)
            assertEquals(133L, end.nextSample)
        }
    }

    @Test
    fun pooledZeroOutputBlocksPreserveOriginalClockAcrossReset() {
        val empty = Rs41DemodulatedBatch(DoubleArray(0), IntArray(0))
        val highRate = clock.copy(sampleRate = 2_048_000)
        Rs41IqEngine().use { engine ->
            assertIs<Rs41Event.Gap>(engine.processDemodulated(empty, 63, 10, highRate).single())
            val sample = Rs41DemodulatedBatch(doubleArrayOf(0.0), intArrayOf(0), 1)
            assertTrue(engine.processDemodulated(sample, 1, 73, highRate).isEmpty())
            assertIs<Rs41Event.Gap>(engine.processDemodulated(empty, 1, 75, highRate).single())
            val end = assertIs<Rs41Event.End>(engine.finish().single())
            assertEquals(76L, end.nextSample)
        }
    }

    @Test
    fun cancellationClosesWorkerOwnedFrontendAndAccountsAcceptedInput() {
        val processed = CountDownLatch(1)
        val closes = AtomicInteger()
        val worker =
            Rs41IqWorker(
                frontendFactory = { source ->
                    val delegate = PortableRs41Frontend(source.sampleRate)
                    object : Rs41Frontend {
                        override fun process(iq: ByteArray, count: Int) =
                            delegate.process(iq, count)

                        override fun close() {
                            closes.incrementAndGet()
                            delegate.close()
                        }
                    }
                },
                beforePublish = { processed.countDown() },
            )
        try {
            assertTrue(worker.offer(ByteArray(32768), 16384, 0, clock))
            assertTrue(processed.await(3, TimeUnit.SECONDS))
            val stats = worker.telemetry.snapshot()
            assertEquals(1L, stats.blocks)
            assertEquals(16384L, stats.samples)
            assertEquals(16_000_000L, stats.inputNanos)
            assertEquals(8, stats.capacity)
        } finally {
            worker.close()
            assertTrue(worker.awaitClosed(3000))
        }
        assertNull(worker.failure)
        assertEquals(1, closes.get())
    }
}
