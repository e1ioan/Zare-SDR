package dev.carpathian.sdr.core.decoders.ais

import java.io.File
import kotlin.math.*
import kotlin.test.*

class AisEngineTest {
    @Test
    fun independentIqToExactWireOnBothChannelsAtBothRates() {
        for (rate in listOf(1024000, 2048000)) {
            val out = AisTestData.decode(AisTestData.raw("dual-$rate"), rate)
            assertEquals(
                AisTestData.expected(),
                out.map { it.channel.nmea + ":" + AisTestData.hex(it.message.copyWire()) }.sorted(),
            )
            assertEquals(9, out.count { it.channel == AisChannel.A })
            assertEquals(9, out.count { it.channel == AisChannel.B })
            val dynamic = out.first { it.message.type == 1 }.report as AisReport.Dynamic
            assertEquals(41.15, dynamic.position!!.latitude, 1e-9)
            assertEquals(-8.6, dynamic.position.longitude, 1e-9)
            assertNull(out.first().receptionUtcMillis)
        }
    }

    @Test
    fun noiseCarrierClockOffsetAndUnequalChannelPowerMatchOracle() {
        val out = AisTestData.decode(AisTestData.raw("impaired-1024000"), 1024000)
        assertEquals(
            AisTestData.expected(),
            out.map { it.channel.nmea + ":" + AisTestData.hex(it.message.copyWire()) }.sorted(),
        )
    }

    @Test
    fun arbitraryComplexChunksHaveIdenticalFramesAndSourceTicks() {
        val data = AisTestData.raw("dual-1024000")
        val base = AisTestData.decode(data, 1024000)
        for (chunk in listOf(1, 7, 511, 2048)) {
            val other = AisTestData.decode(data, 1024000, chunk)
            assertEquals(base.map { it.observedSample }, other.map { it.observedSample })
            assertEquals(base.map { it.signalSampleTwice }, other.map { it.signalSampleTwice })
            assertEquals(
                base.map { AisTestData.hex(it.message.copyWire()) },
                other.map { AisTestData.hex(it.message.copyWire()) },
            )
        }
    }

    @Test
    fun validationIsAtomicCountsAreComplexAndEofIsFinite() {
        val source = AisIqSource("a", "one", 1024000, 162000000)
        val e = AisIqEngine()
        val b = ByteArray(200) { 128.toByte() }
        e.process(b, 100, 0, source)
        assertFailsWith<IllegalArgumentException> { e.process(b, 101, 100, source) }
        assertFailsWith<IllegalArgumentException> { e.process(b, 100, -1, source) }
        assertFailsWith<IllegalArgumentException> { e.process(b, 100, Long.MAX_VALUE / 2, source) }
        assertFailsWith<ArithmeticException> {
            e.process(b, 100, 1024000, source.copy(sampleZeroUtcMillis = Long.MAX_VALUE))
        }
        assertTrue(e.process(b, 100, 100, source).isEmpty())
        assertEquals(200L, e.finish().nextSample)
        assertFailsWith<IllegalStateException> { e.process(b, 100, 200, source) }
        assertEquals(2_000_000, source.copy(sampleRate = 2_000_000).sampleRate)
        assertFailsWith<IllegalArgumentException> { source.copy(hardwareCenterHz = 144800000) }
    }

    @Test
    fun gapsCannotJoinPartialBurstsAndReacquireBothChannels() {
        val data = AisTestData.raw("dual-1024000")
        val base = AisTestData.decode(data, 1024000)
        val cut = base.first().observedSample.toInt() - 10000
        val engine = AisIqEngine()
        val source = AisIqSource("a", "one", 1024000, 162000000)
        val output = ArrayList<AisEvent>()
        var first = 0
        while (first < data.size / 2) {
            val n = minOf(4096, data.size / 2 - first, if (first < cut) cut - first else 4096)
            output.addAll(
                engine.process(
                    data.copyOfRange(first * 2, (first + n) * 2),
                    n,
                    first.toLong(),
                    source,
                    if (first == cut) "Lost input" else null,
                )
            )
            first += n
        }
        val messages = output.filterIsInstance<AisEvent.Message>()
        assertEquals(16, messages.size)
        assertTrue(messages.none { it.message.type == 1 })
        assertTrue(output.filterIsInstance<AisEvent.Gap>().any { it.reason == "Lost input" })
    }

    @Test
    fun finiteTruncationNeverCompletesWithArtificialPadding() {
        val data = AisTestData.raw("dual-1024000")
        val base = AisTestData.decode(data, 1024000)
        val cut = (base.first().observedSample - 5000).toInt()
        assertTrue(AisTestData.decode(data.copyOf(cut * 2), 1024000).isEmpty())
    }

    @Test
    fun noiseAndDcDoNotInventFrames() {
        val rng = java.util.Random(1234)
        val source = AisIqSource("noise", "one", 1024000, 162000000)
        val engine = AisIqEngine()
        val block = ByteArray(32768)
        repeat(640) { i ->
            rng.nextBytes(block)
            assertTrue(
                engine.process(block, 16384, i * 16384L, source).none { it is AisEvent.Message }
            )
        }
        engine.close()
        val dc = ByteArray(2 * 1024000) { 128.toByte() }
        assertTrue(AisTestData.decode(dc, 1024000).isEmpty())
    }

    @Test
    fun sourceTimeRfOffsetsAndFilterDelayAreExplicit() {
        val source = AisIqSource("live", "one", 1024000, 162000000, 1700000000000)
        val out = AisTestData.decode(AisTestData.raw("dual-1024000"), 1024000, source = source)
        for (p in out) {
            assertEquals(1312L, p.observedSample * 2 - p.signalSampleTwice)
            assertEquals(source.utcMillis(p.signalSampleTwice / 2), p.receptionUtcMillis)
            assertEquals(if (p.channel == AisChannel.A) -25000L else 25000L, p.channelOffsetHz)
        }
    }

    @Test
    fun sustainedHostThroughputAndAllocationBounds() {
        val data = AisTestData.raw("dual-1024000")
        val engine = AisIqEngine()
        val source = AisIqSource("benchmark", "one", 1024000, 162000000)
        val block = ByteArray(32768)
        var tick = 0L
        var frames = 0
        val mx =
            java.lang.management.ManagementFactory.getThreadMXBean()
                as? com.sun.management.ThreadMXBean
        val before = mx?.getThreadAllocatedBytes(Thread.currentThread().id)
        val start = System.nanoTime()
        repeat(24) {
            var p = 0
            while (p < data.size / 2) {
                val n = minOf(16384, data.size / 2 - p)
                data.copyInto(block, 0, p * 2, (p + n) * 2)
                frames +=
                    engine.process(block, n, tick, source).filterIsInstance<AisEvent.Message>().size
                p += n
                tick += n
            }
        }
        val seconds = (System.nanoTime() - start) / 1e9
        val allocated = before?.let { mx!!.getThreadAllocatedBytes(Thread.currentThread().id) - it }
        assertEquals(432, frames)
        assertEquals(tick, engine.finish().nextSample)
        println(
            "AIS host benchmark: sourceSeconds=${tick/1024000.0} wallSeconds=$seconds realTimeRatio=${seconds/(tick/1024000.0)} frames=$frames allocatedBytes=$allocated"
        )
    }

    @Test
    fun corruptedIqBurstsAreRejectedAndLaterTrafficRecovers() {
        val data = AisTestData.raw("dual-1024000")
        val base = AisTestData.decode(data, 1024000)
        val damageAt = (base.first().observedSample - 9000).toInt()
        val rng = java.util.Random(99)
        val noise = ByteArray(6000)
        rng.nextBytes(noise)
        noise.copyInto(data, damageAt * 2)
        val decoded = AisTestData.decode(data, 1024000)
        assertEquals(16, decoded.size)
        assertTrue(decoded.none { it.message.type == 1 })
    }
}
