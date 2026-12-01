package dev.carpathian.sdr.core.decoders.acars

import dev.carpathian.sdr.core.decoders.*
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import kotlin.test.*
import org.junit.Test

class AcarsIqTest {
    private val eu = AviationPresets.EUROPE_ACARS.acarsPlan()

    private fun key(r: AcarsIqReport) = "${r.channelHz}:" + AcarsIqFixtures.payload(r)

    private fun expected(
        plan: AcarsChannelPlan,
        mapping: List<Int> = plan.channelsHz.indices.map { it % 4 },
    ) =
        plan.channelsHz
            .flatMapIndexed { i, hz -> AcarsIqFixtures.expected(mapping[i]).map { "$hz:$it" } }
            .sorted()

    @Test
    fun allRegionalPlansFitActualRatesAndRejectVdlAsAcars() {
        for (p in AviationPresets.acars + AviationPresets.plannedVdl2) {
            assertTrue(p.channelsHz.all { kotlin.math.abs(it - p.centerHz) >= 20000 })
            assertTrue(
                AcarsChannelPlan(p.id, p.channelsHz, p.centerHz, p.sampleRate)
                    .accepts(p.sampleRate, p.centerHz)
            )
        }
        assertEquals(2_048_000, AviationPresets.NORTH_AMERICA_ACARS.sampleRate)
        assertEquals(5, AviationPresets.NORTH_AMERICA_ACARS.channelsHz.size)
        assertFalse(AviationPresets.NORTH_AMERICA_ACARS.acarsPlan().accepts(1_024_000, 130_875_000))
        assertEquals(listOf(129_125_000L), AviationPresets.NORTH_AMERICA_LOW.channelsHz)
        for (p in AviationPresets.plannedVdl2) assertFailsWith<IllegalArgumentException> {
            p.acarsPlan()
        }
        assertFailsWith<IllegalArgumentException> {
            AcarsChannelPlan("bad", listOf(131_550_000), 131_550_000, 1_024_000)
        }
        assertFailsWith<IllegalArgumentException> {
            AcarsChannelPlan("wide", listOf(129_125_000, 131_725_000), 130_300_000, 2_048_000)
        }
        assertFailsWith<IllegalArgumentException> {
            AcarsChannelPlan("rate", listOf(131_550_000), 131_625_000, 48_000)
        }
    }

    @Test
    fun simultaneousEuropeAtBothRatesMatchesSevenExternalBlocks() {
        for (rate in listOf(1_024_000, 2_048_000)) {
            val iq = AcarsIqFixtures.generate(eu, rate)
            val r = AcarsIqFixtures.decode(eu, iq, rate)
            assertEquals(expected(eu), r.map(::key).sorted(), "EU at $rate")
            assertTrue(
                r.all { it.source.sampleRate == rate && it.block.source.sampleRate == 64000 }
            )
        }
    }

    @Test
    fun americanMainCapturesFiveChannelsAcrossOnePointSevenMhz() {
        val p = AviationPresets.NORTH_AMERICA_ACARS.acarsPlan()
        val r = AcarsIqFixtures.decode(p, AcarsIqFixtures.generate(p))
        assertEquals(
            expected(p),
            r.map(::key).sorted(),
        ) // identical messages on different carriers stay separate
    }

    @Test
    fun singleChannelRegionalPlansWorkOffDc() {
        for (preset in AviationPresets.acars.drop(2)) {
            val p = preset.acarsPlan()
            assertEquals(
                expected(p),
                AcarsIqFixtures.decode(p, AcarsIqFixtures.generate(p)).map(::key).sorted(),
            )
        }
    }

    @Test
    fun adjacent25khzCarriersDcAndUnequalLevelsStaySeparate() {
        val p =
            AcarsChannelPlan("adjacent", listOf(131_825_000, 131_850_000), 131_625_000, 1_024_000)
        val iq = AcarsIqFixtures.generate(p, dc = 0.15, levels = listOf(0.1, 1.0))
        assertEquals(expected(p), AcarsIqFixtures.decode(p, iq).map(::key).sorted())
    }

    @Test
    fun irregularChunksPreserveExactOriginalIqClocks() {
        val p = AviationPresets.WORLD_ACARS.acarsPlan()
        val iq = AcarsIqFixtures.generate(p)
        val reference = AcarsIqFixtures.decode(p, iq)
        for (chunk in listOf(511, 4093)) {
            val r =
                AcarsIqFixtures.decode(
                    p,
                    iq,
                    chunk = chunk,
                    origin = 5_000_000_001L,
                    utc = 1_700_000_000_000,
                )
            assertEquals(reference.map(::key), r.map(::key))
            for ((a, b) in reference.zip(r)) {
                assertEquals(a.observedSample + 5_000_000_001L, b.observedSample)
                assertEquals(a.signalSampleTwice + 10_000_000_002L, b.signalSampleTwice)
                assertEquals(p.channelsHz[0] - p.centerHz, b.channelOffsetHz)
                assertEquals(b.source.utcMillis(b.signalSampleTwice / 2), b.receptionUtcMillis)
                assertNull(b.block.source.sampleZeroUtcMillis)
            }
        }
    }

    @Test
    fun malformedInputIsAtomicAndGapCannotJoinPartialBlocks() {
        val p = AviationPresets.WORLD_ACARS.acarsPlan()
        val iq = AcarsIqFixtures.generate(p, mapping = listOf(1))
        val e = AcarsIqEngine(p)
        val c = IqClock("one", "segment", p.preferredRate, p.centerHz)
        var at = 0
        val split = (p.preferredRate * 0.74).toInt()
        while (at < split) {
            val n = minOf(16384, split - at)
            e.process(iq.copyOfRange(2 * at, 2 * (at + n)), n, at.toLong(), c)
            at += n
        }
        assertFailsWith<IllegalArgumentException> { e.process(ByteArray(2), 2, at.toLong(), c) }
        assertFailsWith<IllegalArgumentException> { e.process(ByteArray(2), 1, Long.MAX_VALUE, c) }
        assertFailsWith<IllegalArgumentException> {
            e.process(ByteArray(2), 1, at.toLong(), c.copy(sampleRate = 48_000))
        }
        val out = ArrayList<PacketOutput>()
        while (at < iq.size / 2) {
            val n = minOf(16384, iq.size / 2 - at)
            out += e.process(iq.copyOfRange(at * 2, (at + n) * 2), n, at.toLong() + 1, c)
            at += n
        }
        out += e.finish()
        val reports = out.filterIsInstance<PacketOutput.Data>().map { it.report as AcarsIqReport }
        assertEquals(listOf(".LN-DYY"), reports.map { it.block.address })
        assertTrue(
            reports.all { it.observedSample < iq.size / 2 + 1 && it.receptionUtcMillis == null }
        )
    }

    @Test
    fun maximumEightChannelsAndAlternateCompatibleCenter() {
        val p =
            AcarsChannelPlan(
                "eight",
                (0..7).map { 131_500_000L + it * 25_000 },
                131_800_000,
                1_024_000,
            )
        assertEquals(
            expected(p),
            AcarsIqFixtures.decode(p, AcarsIqFixtures.generate(p)).map(::key).sorted(),
        )
        val actualCenter = eu.centerHz - 25000
        val r =
            AcarsIqFixtures.decode(
                eu,
                AcarsIqFixtures.generate(eu, center = actualCenter),
                center = actualCenter,
            )
        assertEquals(expected(eu), r.map(::key).sorted())
        assertTrue(
            r.all {
                it.source.hardwareCenterHz == actualCenter &&
                    it.channelOffsetHz == it.channelHz - actualCenter
            }
        )
    }

    @Test
    fun validInFlightResultsCannotPublishAfterReset() {
        val p = AviationPresets.WORLD_ACARS.acarsPlan()
        val iq = AcarsIqFixtures.generate(p)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val processed = Semaphore(0)
        val w =
            AcarsIqWorker(
                p,
                beforePublish = { out ->
                    if (out.any { it is PacketOutput.Data }) {
                        entered.countDown()
                        processed.release()
                        check(release.await(3, TimeUnit.SECONDS))
                    } else processed.release()
                },
            )
        val c = IqClock("reset", "one", p.preferredRate, p.centerHz)
        var n = 0
        while (n < iq.size / 2 && entered.count > 0) {
            val k = minOf(16384, iq.size / 2 - n)
            assertTrue(w.offer(iq.copyOfRange(n * 2, (n + k) * 2), k, n.toLong(), c))
            assertTrue(processed.tryAcquire(3, TimeUnit.SECONDS))
            n += k
        }
        assertEquals(0, entered.count)
        w.reset("Profile/source changed")
        release.countDown()
        w.finish()
        assertTrue(w.awaitClosed(3000))
        assertNull(w.failure)
        assertTrue(w.drain().none { it is PacketOutput.Data })
        assertTrue(w.telemetry.snapshot().discardedResults >= 1)
        w.close()
    }

    @Test
    fun genericV4HostAcceptsComplexBlocksAndFiniteEof() {
        val processed = Semaphore(0)
        lateinit var worker: AcarsIqWorker
        val decoder =
            object : IqPacketDecoder {
                override val id = "acars-host-test"

                override fun accepts(rate: Int, center: Long) = eu.accepts(rate, center)

                override fun openWorker(): IqPacketWorker =
                    AcarsIqWorker(eu, beforePublish = { processed.release() }).also { worker = it }
            }
        val host = IqPacketHost(decoder)
        host.setEnabled(true)
        host.beginSource("capture")
        val ticket = host.ticket()
        val iq = AcarsIqFixtures.generate(eu)
        var at = 0
        while (at < iq.size / 2) {
            val n = minOf(16384, iq.size / 2 - at)
            assertTrue(
                host.offer(
                    "capture",
                    ticket,
                    iq.copyOfRange(at * 2, (at + n) * 2),
                    n,
                    at.toLong(),
                    eu.preferredRate,
                    eu.centerHz,
                )
            )
            assertTrue(processed.tryAcquire(3, TimeUnit.SECONDS))
            host.poll()
            at += n
        }
        host.endSource("capture", true)
        assertTrue(worker.awaitClosed(3000))
        host.poll()
        val state = host.snapshot()
        assertEquals("Complete", state.status)
        assertEquals(0, state.dropped)
        assertEquals(expected(eu), state.reports.map { key(it as AcarsIqReport) }.sorted())
        assertEquals(iq.size / 2L, state.iq!!.offeredSamples)
        worker.close()
    }

    @Test
    fun workerOverflowStalePublicationAndCancelAreBounded() {
        val gate = CountDownLatch(1)
        val release = CountDownLatch(1)
        val w =
            AcarsIqWorker(
                eu,
                2,
                beforePublish = {
                    gate.countDown()
                    release.await(3, TimeUnit.SECONDS)
                },
            )
        val b = ByteArray(32768) { 127 }
        val c = IqClock("x", "one", 1_024_000, eu.centerHz)
        assertTrue(w.offer(b, 16384, 0, c))
        assertTrue(gate.await(3, TimeUnit.SECONDS))
        assertTrue(w.offer(b, 16384, 16384, c))
        assertTrue(w.offer(b, 16384, 32768, c))
        assertFalse(w.offer(b, 16384, 49152, c))
        assertEquals(1, w.droppedBlocks)
        release.countDown()
        w.finish()
        assertTrue(w.awaitClosed(3000))
        assertNull(w.failure)
        assertTrue(w.drain().none { it is PacketOutput.Data })
        assertTrue(w.telemetry.snapshot().discardedQueued >= 2)
        assertTrue(w.telemetry.snapshot().highWater <= 2)
        w.close()
        assertTrue(w.drain().isEmpty())
    }
}
