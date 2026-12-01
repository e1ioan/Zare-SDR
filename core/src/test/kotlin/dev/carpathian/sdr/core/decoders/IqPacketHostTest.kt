package dev.carpathian.sdr.core.decoders

import dev.carpathian.sdr.core.decoders.ais.*
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.*

class IqPacketHostTest {
    private data class Report(override val source: IqClock, override val observedSample: Long) :
        PacketReport {
        override val protocol = "test"
    }

    private class Worker : IqPacketWorker {
        var results = listOf<PacketOutput>()
        var closed = false
        var entered: CountDownLatch? = null
        var release: CountDownLatch? = null
        override var failure: String? = null
        override val droppedBlocks = 0L
        override var evictedEvents = 0L

        override fun offer(iq: ByteArray, count: Int, first: Long, source: IqClock): Boolean {
            results = results + PacketOutput.Data(Report(source, first + count))
            return true
        }

        override fun drain(): List<PacketOutput> {
            val copy = results
            results = emptyList()
            entered?.countDown()
            check(release?.await(2, TimeUnit.SECONDS) != false)
            return copy
        }

        override fun finish() {
            results = results + PacketOutput.End
        }

        override fun close() {
            closed = true
        }
    }

    private class Plugin : IqPacketDecoder {
        override val id = "test"
        val workers = mutableListOf<Worker>()

        override fun accepts(rate: Int, center: Long) = rate == 1024000 && center == 162000000L

        override fun openWorker() = Worker().also { workers.add(it) }
    }

    @Test
    fun allAcceptedFramesReachStateBeforeHundredPacketHistoryTrimming() {
        val accepted = mutableListOf<Long>()
        val h = IqPacketHost(Plugin()) { _, output ->
            if (output is PacketOutput.Data) accepted.add(output.report.observedSample)
        }
        h.beginSource("live")
        h.setEnabled(true)
        repeat(350) { n ->
            assertTrue(h.offer("live", h.ticket(), ByteArray(20), 10, n * 10L, 1024000, 162000000))
            h.poll()
        }
        assertEquals(350, accepted.size)
        assertEquals(100, h.snapshot().reports.size)
        assertEquals(2510L, h.snapshot().reports.first().observedSample)
        assertEquals(3500L, h.snapshot().reports.last().observedSample)
    }

    @Test
    fun concurrentPooledPublicationAndRetuneOrStopUseOneGate() {
        for (stop in listOf(false, true)) {
            val publicationLock = Any()
            val accepted = mutableListOf<PacketOutput>()
            val host = IqPacketHost(Plugin(), publicationLock) { _, event ->
                check(Thread.holdsLock(publicationLock))
                accepted.add(event)
            }
            host.beginSource("live")
            host.setEnabled(true)
            val oldTicket = host.ticket()
            val report = PacketOutput.Data(Report(IqClock("live", "old", 1024000, 162000000), 100))
            val coordinatorLocked = CountDownLatch(1)
            val allowControl = CountDownLatch(1)
            val result = java.util.concurrent.atomic.AtomicReference<Boolean>()
            val control = thread(isDaemon = true, name = "iq-control") {
                synchronized(publicationLock) {
                    coordinatorLocked.countDown()
                    check(allowControl.await(3, TimeUnit.SECONDS))
                    if (stop) host.endSource("live", false)
                    else host.invalidate("Retuning")
                }
            }
            assertTrue(coordinatorLocked.await(2, TimeUnit.SECONDS))
            val publish = thread(isDaemon = true, name = "iq-publish") {
                result.set(host.publishExternal("live", oldTicket, listOf(report)) { true })
            }
            try {
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1)
                while (publish.state != Thread.State.BLOCKED && System.nanoTime() < deadline)
                    Thread.sleep(1)
                assertEquals(Thread.State.BLOCKED, publish.state)
            } finally {
                allowControl.countDown()
            }
            control.join(2000)
            publish.join(2000)
            assertFalse(control.isAlive, "Control must not wait for a publisher holding the host lock")
            assertFalse(publish.isAlive)
            assertEquals(false, result.get())
            assertTrue(accepted.isEmpty())
            assertTrue(host.snapshot().reports.isEmpty())

            if (!stop) {
                val fresh = PacketOutput.Data(Report(IqClock("live", "new", 1024000, 162005000), 200))
                val ticket = host.ticket()
                assertTrue(host.publishExternal("live", ticket, listOf(fresh, PacketOutput.End)) { true })
                assertFalse(host.publishExternal("live", ticket, listOf(report)) { true })
                assertEquals(listOf(fresh, PacketOutput.End), accepted)
                assertEquals(listOf(fresh.report), host.snapshot().reports)
            }
        }
    }

    @Test
    fun incompatibleSourceNeverCreatesWorkerAndRetuneRejectsCapturedOldEpoch() {
        val plugin = Plugin()
        val h = IqPacketHost(plugin)
        h.beginSource("live")
        h.setEnabled(true)
        assertFalse(h.offer("live", h.ticket(), ByteArray(20), 10, 0, 1024000, 144800000))
        assertTrue(plugin.workers.isEmpty())
        val old = h.ticket()
        h.invalidate("gain changed")
        assertFalse(h.offer("live", old, ByteArray(20), 10, 0, 1024000, 162000000))
        assertTrue(h.offer("live", h.ticket(), ByteArray(20), 10, 100, 1024000, 162000000))
        h.poll()
        assertTrue(h.snapshot().status.contains("TEST"))
        assertFalse(h.snapshot().status.contains("AIS"))
        assertEquals(110L, h.snapshot().reports.single().observedSample)
        assertEquals(1024000, h.snapshot().reports.single().source.sampleRate)
    }

    @Test
    fun cancelledAlreadyDrainedOutputCannotAppearAfterRetune() {
        val plugin = Plugin()
        val h = IqPacketHost(plugin)
        h.beginSource("live")
        h.setEnabled(true)
        h.offer("live", h.ticket(), ByteArray(20), 10, 0, 1024000, 162000000)
        val w = plugin.workers.single()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        w.entered = entered
        w.release = release
        val poll = thread { h.poll() }
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        h.invalidate("retune")
        release.countDown()
        poll.join(2000)
        assertFalse(poll.isAlive)
        assertTrue(h.snapshot().reports.isEmpty())
        assertTrue(w.closed)
    }

    @Test
    fun iqClockGapsMakeNewBindingAndNaturalEofKeepsOnlyAcceptedInput() {
        val plugin = Plugin()
        val h = IqPacketHost(plugin)
        h.beginSource("replay")
        h.setEnabled(true)
        h.offer("replay", h.ticket(), ByteArray(20), 10, 0, 1024000, 162000000)
        h.offer("replay", h.ticket(), ByteArray(20), 10, 9999, 1024000, 162000000)
        assertEquals(2, plugin.workers.size)
        assertTrue(plugin.workers.first().closed)
        h.endSource("replay", true)
        h.poll()
        assertEquals(10009L, h.snapshot().reports.single().observedSample)
        assertEquals("Complete", h.snapshot().status)
        assertFalse(h.wants("replay", h.ticket()))
    }

    @Test
    fun actualDualChannelFixtureThroughV4HostHasExactKnownWireAndComplexClocks() {
        val data = File("src/test/resources/decoders/ais/dual-1024000.cu8").readBytes()
        val host = IqPacketHost(AisIqDecoder())
        host.beginSource("fixture")
        host.setEnabled(true)
        var first = 0
        while (first < data.size / 2) {
            val count = minOf(16384, data.size / 2 - first)
            assertTrue(
                host.offer(
                    "fixture",
                    host.ticket(),
                    data.copyOfRange(first * 2, (first + count) * 2),
                    count,
                    first.toLong(),
                    1024000,
                    162000000,
                )
            )
            first += count
            Thread.sleep(10)
            host.poll()
        }
        host.endSource("fixture", true)
        val deadline = System.nanoTime() + 3_000_000_000
        while (host.snapshot().status != "Complete" && System.nanoTime() < deadline) {
            Thread.sleep(5)
            host.poll()
        }
        assertEquals("Complete", host.snapshot().status)
        assertEquals(0L, host.snapshot().dropped)
        val messages = host.snapshot().reports.filterIsInstance<AisPacketReport>()
        val actual =
            messages
                .map {
                    it.event.channel.nmea +
                        ":" +
                        it.event.message.copyWire().joinToString("") { b ->
                            "%02x".format(b.toInt() and 255)
                        }
                }
                .sorted()
        val expected =
            File("src/test/resources/decoders/ais/expected-wire.tsv")
                .readLines()
                .map { it.replace('\t', ':') }
                .sorted()
        assertEquals(expected, actual)
        assertTrue(
            messages.all {
                it.source.sampleRate == 1024000 && it.source.sampleZeroUtcMillis == null
            }
        )
        val targets = receivedTargets(messages)
        assertTrue(targets.any { it.protocol == "ais" && it.position != null })
    }

    @Test
    fun mailboxLossIsPublishedBeforeRemainingFrames() {
        val plugin = Plugin()
        val output = mutableListOf<PacketOutput>()
        val h = IqPacketHost(plugin) { _, event -> output.add(event) }
        h.beginSource("live")
        h.setEnabled(true)
        h.offer("live", h.ticket(), ByteArray(20), 10, 0, 1024000, 162000000)
        plugin.workers.single().evictedEvents = 2
        h.poll()
        assertTrue(output.first() is PacketOutput.Gap)
        assertTrue(output.last() is PacketOutput.Data)
    }
}
