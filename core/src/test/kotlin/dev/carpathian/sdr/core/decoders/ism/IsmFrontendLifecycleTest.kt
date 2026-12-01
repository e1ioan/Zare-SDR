package dev.carpathian.sdr.core.decoders.ism

import dev.carpathian.sdr.core.decoders.*
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*
import org.junit.Test

class IsmFrontendLifecycleTest {
    private val clock = IqClock("resource-test", "0", 1024000, 433920000)

    @Test
    fun ownsFrontendAcrossGapsSourceChangesFinishAndInvalidInput() {
        var created = 0
        var closed = 0
        val engine = IsmIqEngine { source ->
            created++
            val delegate = PortableIsmFrontend(source.sampleRate)
            object : IsmFrontend {
                override fun process(iq: ByteArray, count: Int, first: Long) =
                    delegate.process(iq, count, first)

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
    fun pooledBatchValidationPrecedesClockAndParserChanges() {
        val batch = IsmPulseBatch()
        IsmIqEngine().use { engine ->
            assertIs<IsmEvent.Gap>(engine.processPulses(batch, 3, 100, clock).single())
            batch.count = 2
            batch.offsets[0] = 0
            batch.offsets[1] = 4
            batch.highs[0] = 500.0
            batch.highs[1] = 500.0
            batch.types[1] = 2
            batch.gaps[1] = Double.NaN
            assertFailsWith<IllegalArgumentException> { engine.processPulses(batch, 5, 103, clock) }
            batch.gaps[1] = 650.0
            batch.offsets[1] = 0
            assertFailsWith<IllegalArgumentException> { engine.processPulses(batch, 5, 103, clock) }
            batch.offsets[1] = 3
            assertFailsWith<IllegalArgumentException> { engine.processPulses(batch, 5, 103, clock) }
            batch.offsets[1] = 4
            batch.types[1] = 3
            assertFailsWith<IllegalArgumentException> { engine.processPulses(batch, 5, 103, clock) }
            batch.types[1] = 2
            assertTrue(engine.processPulses(batch, 5, 103, clock).isEmpty())
            assertEquals(IsmEvent.End(clock, 108L), engine.finish().single())
        }
    }

    @Test
    fun zeroEventBlocksAdvanceClockAndNewSegmentResetsGrid() {
        val batch = IsmPulseBatch()
        val highRate = clock.copy(sampleRate = 2_048_000)
        IsmIqEngine().use { engine ->
            assertIs<IsmEvent.Gap>(engine.processPulses(batch, 7, 10, highRate).single())
            assertTrue(engine.processPulses(batch, 1, 17, highRate).isEmpty())
            batch.count = 1
            batch.highs[0] = 500.0
            batch.offsets[0] = 7
            assertIs<IsmEvent.Gap>(engine.processPulses(batch, 8, 19, highRate).single())
            assertEquals(IsmEvent.End(highRate, 27L), engine.finish().single())
        }
    }

    @Test
    fun cancellationClosesWorkerOwnedFrontendAndAccountsAcceptedInput() {
        val processed = CountDownLatch(1)
        val closes = AtomicInteger()
        val worker =
            IsmIqWorker(
                frontendFactory = { source ->
                    val delegate = PortableIsmFrontend(source.sampleRate)
                    object : IsmFrontend {
                        override fun process(iq: ByteArray, count: Int, first: Long) =
                            delegate.process(iq, count, first)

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
