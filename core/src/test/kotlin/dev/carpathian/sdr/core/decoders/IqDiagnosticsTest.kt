package dev.carpathian.sdr.core.decoders

import dev.carpathian.sdr.core.decoders.adsb.*
import dev.carpathian.sdr.core.decoders.ais.*
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.*

class IqDiagnosticsTest {
    private data class Report(override val source: IqClock, override val observedSample: Long) :
        PacketReport {
        override val protocol = "test"
    }

    private class Worker : IqPacketWorker {
        override val overflowRecoverySupported = true
        override var droppedBlocks = 0L
        override val evictedEvents = 0L
        override var failure: String? = null
        var closed = false
        var overflow = false
        var refusal = false
        var events = listOf<PacketOutput>()
        var entered: CountDownLatch? = null
        var release: CountDownLatch? = null

        override fun offer(iq: ByteArray, count: Int, first: Long, source: IqClock): Boolean {
            if (refusal) return false
            if (overflow) {
                overflow = false
                droppedBlocks++
                events = emptyList()
                return false
            }
            events = events + PacketOutput.Data(Report(source, first + count))
            return true
        }

        override fun drain(): List<PacketOutput> {
            val out = events
            events = emptyList()
            entered?.countDown()
            check(release?.await(3, TimeUnit.SECONDS) != false)
            return out
        }

        override fun finish() {
            events = events + PacketOutput.End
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
    fun malformedInputIsNotAnOverflowAndVariableComplexCountsStayContinuous() {
        val p = Plugin()
        val h = IqPacketHost(p)
        h.beginSource("live")
        h.setEnabled(true)
        assertFalse(h.offer("live", h.ticket(), ByteArray(32770), 16385, 0, 1024000, 162000000))
        assertEquals(1L, h.snapshot().iq!!.rejectedInput)
        assertEquals(0L, h.snapshot().iq!!.queueOverflows)
        assertTrue(p.workers.isEmpty())
        var first = 500L
        for (n in listOf(1, 31, 16384, 7, 4096, 3)) {
            assertTrue(
                h.offer("live", h.ticket(), ByteArray(n * 2 + 3), n, first, 1024000, 162000000)
            )
            first += n
        }
        assertEquals(first, h.snapshot().iq!!.nextSample)
        assertEquals(500L, h.snapshot().iq!!.firstSample)
        assertEquals(0L, h.snapshot().iq!!.sourceGaps)
        val ticket = h.ticket()
        assertTrue(h.offer("live", ticket, ByteArray(20), 10, first + 9, 1024000, 162000000))
        assertEquals(1L, h.snapshot().iq!!.sourceGaps)
        assertEquals(9L, h.snapshot().iq!!.missingSamples)
        assertEquals(first, h.snapshot().iq!!.gapExpected)
        assertFalse(h.offer("live", ticket, ByteArray(20), 10, first + 19, 1024000, 162000000))
        assertEquals(1L, h.snapshot().iq!!.staleOffers)
    }

    @Test
    fun overflowReusesWorkerButRejectsDataDrainedBeforeRevisionChanged() {
        val p = Plugin()
        val h = IqPacketHost(p)
        h.beginSource("live")
        h.setEnabled(true)
        assertTrue(h.offer("live", h.ticket(), ByteArray(20), 10, 0, 1024000, 162000000))
        val w = p.workers.single()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        w.entered = entered
        w.release = release
        val poll = thread { h.poll() }
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        w.overflow = true
        assertFalse(h.offer("live", h.ticket(), ByteArray(20), 10, 10, 1024000, 162000000))
        release.countDown()
        poll.join(2000)
        assertFalse(poll.isAlive)
        assertTrue(h.snapshot().reports.isEmpty())
        assertFalse(w.closed)
        assertTrue(h.offer("live", h.ticket(), ByteArray(20), 10, 20, 1024000, 162000000))
        h.poll()
        assertEquals(30L, h.snapshot().reports.single().observedSample)
        assertEquals(1, p.workers.size)
        assertEquals(1L, h.snapshot().iq!!.queueOverflows)
        assertEquals(1L, h.snapshot().iq!!.workerStarts)
        assertEquals(0L, h.snapshot().iq!!.sourceGaps)
        w.refusal = true
        assertFalse(h.offer("live", h.ticket(), ByteArray(20), 10, 30, 1024000, 162000000))
        assertEquals(1L, h.snapshot().iq!!.workerRefusals)
        assertEquals(1L, h.snapshot().iq!!.queueOverflows)
        assertTrue(w.closed)
    }

    @Test
    fun realAisAndAdsbRecoverWithOriginalEightBlockQueuesAndOneThread() {
        for (adsb in listOf(false, true)) {
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val runtime =
                object : IqWorkerRuntime {
                    override fun onThreadStart() {
                        entered.countDown()
                        check(release.await(3, TimeUnit.SECONDS))
                    }
                }
            val plugin = if (adsb) AdsbIqDecoder(runtime) else AisIqDecoder(runtime)
            val rate = if (adsb) 2048000 else 1024000
            val center = if (adsb) 1090000000L else 162000000L
            val h = IqPacketHost(plugin)
            h.beginSource("live")
            h.setEnabled(true)
            val iq = ByteArray(32768) { 127 }
            val n = iq.size / 2
            try {
                assertTrue(h.offer("live", h.ticket(), iq, n, 0, rate, center))
                assertTrue(entered.await(2, TimeUnit.SECONDS))
                for (i in 1..7) assertTrue(
                    h.offer("live", h.ticket(), iq, n, i * n.toLong(), rate, center)
                )
                assertFalse(h.offer("live", h.ticket(), iq, n, 8 * n.toLong(), rate, center))
                assertTrue(h.offer("live", h.ticket(), iq, n, 9 * n.toLong(), rate, center))
                h.endSource("live", true)
                release.countDown()
                val deadline = System.nanoTime() + 3_000_000_000L
                while (h.snapshot().status != "Complete" && System.nanoTime() < deadline) {
                    Thread.sleep(5)
                    h.poll()
                }
                assertEquals("Complete", h.snapshot().status)
                val d = h.snapshot().iq!!
                assertEquals(1L, d.queueOverflows)
                assertEquals(0L, d.rejectedInput)
                assertEquals(0L, d.sourceGaps)
                assertEquals(1L, d.workerStarts)
                assertEquals(8, d.worker!!.capacity)
                assertEquals(8L, d.worker!!.discardedQueued)
                assertEquals(1L, d.worker!!.starts)
                assertEquals(1L, d.worker!!.blocks)
            } finally {
                release.countDown()
                h.endSource("live", false)
            }
        }
    }

    @Test
    fun timingAccountingSeparatesCpuWallQueueWaitAndRetiredEpochs() {
        val meter = IqTelemetry()
        val token = meter.token()
        meter.processed(token, 1024, 1024000, 2_000_000, 500_000, 700_000, true, 3, 2, 1, 8, 1)
        val d = meter.snapshot()
        assertEquals(1_000_000L, d.inputNanos)
        assertEquals(2.0, d.wallNanos.toDouble() / d.inputNanos)
        assertEquals(.5, d.cpuNanos.toDouble() / d.cpuInputNanos)
        assertEquals(700_000L, d.maxWaitNanos)
        assertEquals(3L, d.crcFailures)
        meter.reset()
        meter.processed(token, 1024, 1024000, 2_000_000, 500_000, 0, false, 3, 0, 0, 0, 1)
        assertEquals(0L, meter.snapshot().blocks)
        assertEquals(0L, meter.snapshot().crcFailures)
    }

    @Test
    fun crcFailureCountersDoNotMislabelUnknownModeSParityOrUnsupportedFormats() {
        val p = ModeSParser()
        val good = ModeSFrame.fromHex("8D40621D58C382D690C8AC2863A7")
        assertNotNull(p.parse(good, 0, 2048000))
        val bad = good.copyBytes()
        bad[5] = (bad[5].toInt() xor 1).toByte()
        assertNull(p.parse(ModeSFrame.fromBytes(bad), 100, 2048000))
        assertEquals(1L, p.crcFailures)
        assertNull(p.parse(ModeSFrame.fromHex("5D112233000001"), 200, 2048000))
        assertEquals(1L, p.unverifiedParity)
        assertEquals(1L, p.crcFailures)
        val unsupported = good.copyBytes()
        unsupported[0] = 0x95.toByte()
        assertNull(p.parse(ModeSFrame.fromBytes(unsupported), 300, 2048000))
        assertEquals(1L, p.unsupported)
        val ap = ModeSParser()
        assertNull(ap.parse(ModeSFrame.fromHex("20112233000001"), 0, 2048000))
        assertEquals(0L, ap.crcFailures)
        assertEquals(1L, ap.unverifiedParity)
    }

    @Test
    fun aisCrcCountersRequireACompleteFramedCandidateAndNeverCountAsQueueLoss() {
        var failures = 0
        var valid = 0
        val h = AisHdlc { valid++ }
        h.onCrcFailure = { failures++ }
        fun flag() {
            repeat(8) { h.bit(0x7e and (1 shl it) != 0) }
        }
        fun wire(bytes: ByteArray) {
            var ones = 0
            for (b in bytes) repeat(8) {
                val bit = b.toInt() and (1 shl it) != 0
                h.bit(bit)
                ones = if (bit) ones + 1 else 0
                if (ones == 5) {
                    h.bit(false)
                    ones = 0
                }
            }
        }
        val good =
            File("src/test/resources/decoders/ais/expected-wire.tsv")
                .readLines()
                .first()
                .substringAfter('\t')
                .chunked(2)
                .map { it.toInt(16).toByte() }
                .toByteArray()
        val bad = good.copyOf()
        bad[5] = (bad[5].toInt() xor 1).toByte()
        flag()
        wire(good)
        flag()
        wire(bad)
        flag()
        assertEquals(1, valid)
        assertEquals(1, failures)
        h.bit(false)
        h.bit(true)
        flag()
        assertEquals(1, failures)
    }
}
