package dev.carpathian.sdr.core.decoders

import dev.carpathian.sdr.core.decoders.aprs.*
import dev.carpathian.sdr.core.decoders.ax25.Ax25Frame
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.*
import org.junit.Test

class PacketHostTest {
    private data class Report(override val source: PacketClock, override val observedSample: Long) :
        PacketReport {
        override val protocol = "test"
    }

    private class Worker : PacketWorker {
        var results = listOf<PacketOutput>()
        var finished = false
        var closed = false
        var drainEntered: CountDownLatch? = null
        var allowDrain: CountDownLatch? = null
        override var failure: String? = null
        override var droppedBlocks = 0L

        override fun offer(pcm: FloatArray, count: Int, first: Long, source: PacketClock): Boolean {
            results = results + PacketOutput.Data(Report(source, first + count))
            return true
        }

        override fun drain(): List<PacketOutput> {
            val result = results
            results = emptyList()
            drainEntered?.countDown()
            check(allowDrain?.await(2, TimeUnit.SECONDS) != false)
            return result
        }

        override fun finish() {
            finished = true
            results = results + PacketOutput.End
        }

        override fun close() {
            closed = true
        }
    }

    private class Plugin : PacketDecoder {
        override val id = "test"
        val workers = mutableListOf<Worker>()

        override fun accepts(rate: Int) = rate == 64000

        override fun openWorker() = Worker().also { workers.add(it) }
    }

    @Test
    fun staleInputCannotCreateWorkerAfterRetuneOrDisable() {
        val p = Plugin()
        val h = PacketHost(p)
        h.beginSource("live")
        h.setEnabled(true)
        val old = h.ticket()
        h.invalidate("retune")
        assertFalse(h.offer("live", old, FloatArray(10), 10, 0, 64000))
        assertTrue(p.workers.isEmpty())
        assertTrue(h.offer("live", h.ticket(), FloatArray(10), 10, 10, 64000))
        h.setEnabled(false)
        h.poll()
        assertTrue(h.snapshot().reports.isEmpty())
        assertTrue(p.workers.single().closed)
    }

    @Test
    fun finalPublicationRejectsResultsDrainedBeforeAConcurrentSeek() {
        val p = Plugin()
        val h = PacketHost(p)
        h.beginSource("wav")
        h.setEnabled(true)
        h.offer("wav", h.ticket(), FloatArray(10), 10, 0, 64000)
        val w = p.workers.single()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        w.drainEntered = entered
        w.allowDrain = release
        val consumer = thread { h.poll() }
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        h.gap("wav", "seek")
        release.countDown()
        consumer.join(2000)
        assertFalse(consumer.isAlive)
        assertTrue(h.snapshot().reports.isEmpty())
    }

    @Test
    fun independentSourceRejectsOldCallbacksAndNaturalEofKeepsAcceptedPackets() {
        val p = Plugin()
        val h = PacketHost(p)
        h.setEnabled(true)
        h.beginSource("first")
        val old = h.ticket()
        h.beginSource("second")
        assertFalse(h.offer("first", old, FloatArray(10), 10, 0, 64000))
        h.offer("second", h.ticket(), FloatArray(10), 10, 0, 64000)
        h.endSource("second", true)
        h.poll()
        assertEquals(1, h.snapshot().reports.size)
        assertEquals("Complete", h.snapshot().status)
        assertFalse(h.wants("second", h.ticket()))
    }

    @Test
    fun historyRemainsBoundedAndFailureStaysInsidePlugin() {
        val p = Plugin()
        val h = PacketHost(p)
        h.setEnabled(true)
        h.beginSource("live")
        repeat(400) {
            h.offer("live", h.ticket(), FloatArray(10), 10, it * 10L, 64000)
            h.poll()
        }
        assertEquals(100, h.snapshot().reports.size)
        p.workers.last().failure = "test failure"
        h.poll()
        assertTrue(h.snapshot().status.contains("test failure"))
    }

    @Test
    fun sampleGapRejectsAnAlreadyDrainedResultBeforeNewSegmentPublication() {
        val p = Plugin()
        val h = PacketHost(p)
        h.beginSource("wav")
        h.setEnabled(true)
        h.offer("wav", h.ticket(), FloatArray(10), 10, 0, 64000)
        val w = p.workers.single()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        w.drainEntered = entered
        w.allowDrain = release
        val consumer = thread { h.poll() }
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        h.offer("wav", h.ticket(), FloatArray(10), 10, 9000, 64000)
        release.countDown()
        consumer.join(2000)
        assertTrue(h.snapshot().reports.isEmpty())
        h.poll()
        assertEquals(9010L, h.snapshot().reports.single().observedSample)
    }

    @Test
    fun realPacketPluginKeepsIndependentDireWolfWireFramesAtFiniteEof() {
        val host = PacketHost(AprsPacketDecoder())
        host.beginSource("wav")
        host.setEnabled(true)
        val reader =
            dev.carpathian.sdr.core.WavPcmReader(
                java.io.File("src/test/resources/decoders/aprs/direwolf-48000.wav")
            )
        reader.use { r ->
            val block = FloatArray(2048)
            var first = 0L
            while (true) {
                val n = r.read(block)
                if (n == 0) break
                assertTrue(host.offer("wav", host.ticket(), block, n, first, 48000))
                first += n
                Thread.sleep(2)
                host.poll()
            }
        }
        host.endSource("wav", true)
        val end = System.nanoTime() + 2_000_000_000
        while (host.snapshot().status != "Complete" && System.nanoTime() < end) {
            Thread.sleep(5)
            host.poll()
        }
        assertEquals("Complete", host.snapshot().status)
        val actual =
            host.snapshot().reports.filterIsInstance<AprsPacketReport>().map {
                it.packet.frame.copyWire().joinToString("") { b ->
                    "%02x".format(b.toInt() and 255)
                }
            }
        assertEquals(
            java.io.File("src/test/resources/decoders/aprs/expected-wire.hex").readLines(),
            actual,
        )
        assertTrue(
            host.snapshot().reports.all {
                it.source.sampleRate == 48000 &&
                    it.source.hardwareCenterHz == null &&
                    it.source.sampleZeroUtcMillis == null
            }
        )
    }

    private fun packets(): List<AprsEvent.Packet> {
        val wire =
            javaClass
                .getResourceAsStream("/decoders/aprs/expected-wire.hex")!!
                .bufferedReader()
                .readLines()
                .filter { it.isNotBlank() && !it.startsWith("#") }
                .map { line -> line.trim().chunked(2).map { it.toInt(16).toByte() }.toByteArray() }
        val source = PacketClock("recording", "one", 48000)
        return wire.mapIndexed { i, b ->
            val frame = Ax25Frame.parse(b)!!
            AprsEvent.Packet(source, i * 48000L, frame, AprsParser.parse(frame))
        }
    }

    @Test
    fun stationStatusDoesNotRefreshPositionClockAndSourceNamespaceIsIndependent() {
        val sourcePackets = packets()
        val position = sourcePackets.first { it.report is AprsReport.Position }
        val status =
            position.copy(
                observedFlagEndSample = position.observedFlagEndSample + 48000,
                report = AprsReport.Status("still here"),
            )
        val other = position.copy(source = position.source.copy(sourceId = "live"))
        val targets = receivedTargets(listOf(position, status, other).map(::AprsPacketReport))
        assertEquals(2, targets.size)
        assertEquals(position.observedFlagEndSample, targets.first().position!!.sample)
        assertEquals(status.observedFlagEndSample, targets.first().lastReport.observedSample)
    }

    @Test
    fun segmentChangesBreakTrailsAndUnsupportedPacketsNeverInventPositions() {
        val position = packets().first { it.report is AprsReport.Position }
        val unsupported = position.copy(report = AprsReport.Unsupported(96))
        assertTrue(receivedTargets(listOf(AprsPacketReport(unsupported))).isEmpty())
        val next = position.copy(source = position.source.copy(segmentId = "two"))
        val target = receivedTargets(listOf(position, next).map(::AprsPacketReport)).single()
        assertEquals(1, target.trail.size)
        assertEquals("two", target.position!!.source.segmentId)
    }
}
