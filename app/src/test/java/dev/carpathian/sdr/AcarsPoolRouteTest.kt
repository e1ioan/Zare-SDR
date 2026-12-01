package dev.carpathian.sdr

import dev.carpathian.sdr.core.decoders.PacketHost
import dev.carpathian.sdr.core.decoders.PacketOutput
import dev.carpathian.sdr.core.decoders.acars.AcarsChannelPlan
import dev.carpathian.sdr.core.decoders.acars.AviationPresets
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class AcarsPoolRouteTest {
    private val plan = AviationPresets.EUROPE_ACARS.acarsPlan()

    private data class Batch(
        val epoch: Long,
        val generation: Int = 0,
        val center: Long = 131_625_000,
        val origin: Long = 0,
        val firstPcm: Long = 0,
    ) {
        val through = origin + (firstPcm + 1) * 16
    }

    private class FakePort : AcarsPoolRoute.Port {
        val events = LinkedBlockingQueue<String>()
        val batches = LinkedBlockingQueue<Batch>(2)
        val blockedRead = AtomicReference<Pair<CountDownLatch, CountDownLatch>?>()
        @Volatile var epoch = 1L
        @Volatile var detached = false
        @Volatile var retired = false
        @Volatile var reached = false
        var fenceGate: CountDownLatch? = null
        @Volatile var drops = 0L
        private var batchesRead = 0L
        private var nextHandle = 1L

        fun offer(batch: Batch) {
            if (!batches.offer(batch)) {
                ++drops
                ++epoch
            }
        }

        override fun attach(plan: AcarsChannelPlan): Long {
            events.add("attach:${plan.id}")
            detached = false
            retired = false
            return nextHandle++
        }

        override fun read(handle: Long, pcm: Array<FloatArray>, timing: LongArray): Int {
            blockedRead.getAndSet(null)?.let { (entered, release) ->
                entered.countDown()
                check(release.await(3, TimeUnit.SECONDS))
            }
            val batch = batches.poll() ?: return 0
            batchesRead++
            events.add(
                "read:${batch.epoch}:${batch.generation}:${if (detached) "tail" else "live"}"
            )
            longArrayOf(
                    batch.epoch,
                    batch.generation.toLong(),
                    batch.center,
                    1_024_000,
                    batch.origin,
                    batch.firstPcm,
                    batch.through,
                )
                .copyInto(timing)
            for (row in pcm) row[0] = 0f
            return 1
        }

        override fun current(handle: Long, epoch: Long) = !retired && epoch == this.epoch

        override fun reached(handle: Long, fence: PoolRoute.Fence): Boolean {
            if (!reached) {
                events.offer("waiting:${fence.generation}:${fence.through}")
                fenceGate?.let { check(it.await(3, TimeUnit.SECONDS)) }
            }
            return reached
        }

        override fun stats(handle: Long, values: LongArray) {
            values.fill(0)
            values[0] = batchesRead
            values[1] = batchesRead
            values[2] = drops
        }

        override fun detach(handle: Long): Boolean {
            events.add("detach")
            detached = true
            return true
        }

        override fun retire(handle: Long) {
            events.add("retire")
            retired = true
        }

        override fun release(handle: Long) {
            events.add("release")
        }
    }

    private inner class Harness(
        initial: AcarsPoolRoute.Selection? = AcarsPoolRoute.Selection(plan, 7)
    ) : AutoCloseable {
        val selection = AtomicReference(initial)
        val input = AtomicReference(0 to plan.centerHz)
        val port = FakePort()
        val output = LinkedBlockingQueue<PacketOutput>()
        val errors = LinkedBlockingQueue<String>()
        val route =
            AcarsPoolRoute(
                "receiver-test",
                null,
                port,
                selection::get,
                currentInput = { generation, center -> input.get() == (generation to center) },
                publish = { ticket, events, current ->
                    if (selection.get()?.ticket != ticket || !current()) false
                    else {
                        output.addAll(events)
                        true
                    }
                },
                onError = { errors.add(it) },
            )
        val release = CountDownLatch(1)
        val entered = CountDownLatch(1)

        fun holdRead() {
            port.blockedRead.set(entered to release)
        }

        fun start() {
            route.start()
            assertTrue(route.awaitReady())
        }

        fun event(expected: String) {
            assertEquals(expected, port.events.poll(3, TimeUnit.SECONDS))
        }

        fun gap() {
            assertTrue(output.poll(3, TimeUnit.SECONDS) is PacketOutput.Gap)
        }

        override fun close() {
            release.countDown()
            route.stop()
            route.awaitClosed()
            assertTrue(errors.toString(), errors.isEmpty())
        }
    }

    @Test
    fun startAttachesSelectedPlanAndPublishes() {
        Harness(null).use { h ->
            h.start()
            assertNull(h.port.events.poll())
            h.selection.set(AcarsPoolRoute.Selection(plan, 7))
            h.event("attach:eu-acars")
            h.port.offer(Batch(1))
            h.event("read:1:0:live")
            h.gap()
        }
    }

    @Test
    fun diagnosticsRefreshWithoutFramesAndKeepFinalCounters() = runBlocking {
        Harness().use { h ->
            val state = PacketHost.Snapshot(enabled = true, source = "receiver-test", revision = 7)
            h.start()
            val initial = withTimeout(3_000) { h.route.diagnostics.filterNotNull().first() }
            assertTrue(acarsPoolDiagnosticsText(state, initial).contains("· Active"))
            assertTrue(initial.summary.contains("batches=0 "))
            h.port.offer(Batch(1))
            val progress =
                withTimeout(3_000) {
                    h.route.diagnostics.filterNotNull().first { it.summary.contains("batches=1 ") }
                }
            assertTrue(progress.active)
            assertTrue(progress.summary.contains("validatedFrames=0"))
            assertFalse(
                acarsPoolDiagnosticsText(state.copy(source = "receiver-next"), progress)
                    .contains("batches=1 ")
            )
            assertTrue(
                acarsPoolDiagnosticsText(state.copy(revision = 8), progress).contains("Last attachment")
            )
            h.route.stop()
            h.route.awaitClosed()
            val retired = checkNotNull(h.route.diagnostics.value)
            assertFalse(retired.active)
            assertEquals(progress.summary, retired.summary)
            assertTrue(acarsPoolDiagnosticsText(state, retired).contains("Last attachment"))
        }
    }

    @Test
    fun retuneRejectsOldGenerationAndAcceptsNewEpoch() {
        Harness().use { h ->
            h.holdRead()
            h.start()
            h.event("attach:eu-acars")
            assertTrue(h.entered.await(3, TimeUnit.SECONDS))
            h.port.offer(Batch(1))
            val retuned = plan.centerHz + 5_000
            h.input.set(1 to retuned)
            h.port.epoch = 2
            h.port.offer(Batch(2, 1, retuned, origin = 4096))
            h.release.countDown()
            h.event("read:1:0:live")
            h.event("read:2:1:live")
            h.gap()
            assertTrue(h.output.isEmpty())
        }
    }

    @Test
    fun stopGatesCopiedOutputBeforeRetireDetachRelease() {
        Harness().use { h ->
            h.holdRead()
            h.start()
            h.event("attach:eu-acars")
            assertTrue(h.entered.await(3, TimeUnit.SECONDS))
            h.port.offer(Batch(1))
            h.route.stop()
            h.release.countDown()
            h.route.awaitClosed()
            h.event("read:1:0:live")
            h.event("retire")
            h.event("detach")
            h.event("release")
            assertTrue(h.output.isEmpty())
        }
    }

    @Test
    fun replayEofWaitsForFenceThenDrainsAndFinishes() {
        Harness().use { h ->
            h.start()
            h.event("attach:eu-acars")
            val fenceGate = CountDownLatch(1)
            h.port.fenceGate = fenceGate
            val completed = AtomicReference<Boolean>()
            val waiter =
                thread(isDaemon = true) {
                    completed.set(h.route.finish(PoolRoute.Fence(0, 32)))
                }
            h.event("waiting:0:32")
            h.port.offer(Batch(1))
            h.port.offer(Batch(1, firstPcm = 1))
            h.port.reached = true
            fenceGate.countDown()
            waiter.join(3_000)
            assertFalse(waiter.isAlive)
            assertEquals(true, completed.get())
            val events = h.port.events.toList()
            val detach = events.indexOf("detach")
            assertTrue(events.toString(), detach >= 0)
            assertTrue(events.toString(), events.lastIndexOf("read:1:0:tail") > detach)
            assertTrue(events.toString(), events.indexOf("retire") > detach)
            h.gap()
            assertEquals(PacketOutput.End, h.output.poll())
            assertTrue(h.output.isEmpty())
        }
    }

    @Test
    fun replayEofWithoutAPlanReportsThatNoTerminalEventWasPublished() {
        Harness(null).use { h ->
            h.start()
            assertFalse(h.route.finish(null))
            assertTrue(h.output.isEmpty())
        }
    }

    @Test
    fun fullQueueInvalidatesQueuedPcmAndReanchorsNextEpoch() {
        Harness().use { h ->
            h.holdRead()
            h.start()
            h.event("attach:eu-acars")
            assertTrue(h.entered.await(3, TimeUnit.SECONDS))
            h.port.offer(Batch(1))
            h.port.offer(Batch(1, firstPcm = 1))
            h.port.offer(Batch(1, firstPcm = 2))
            assertEquals(1L, h.port.drops)
            h.release.countDown()
            h.event("read:1:0:live")
            h.event("read:1:0:live")
            h.port.offer(Batch(2, origin = 48))
            h.event("read:2:0:live")
            h.gap()
            h.route.stop()
            h.route.awaitClosed()
            assertTrue(h.output.isEmpty())
            assertTrue(h.route.summary.orEmpty().contains("outputDrop=1 "))
        }
    }
}
