package dev.carpathian.sdr.core.decoders.aprs

import dev.carpathian.sdr.core.WavPcmReader
import dev.carpathian.sdr.core.decoders.ax25.*
import java.io.File
import kotlin.test.*

class AprsEngineTest {
    private fun fixture(rate: Int) = File("src/test/resources/decoders/aprs/direwolf-$rate.wav")

    private fun read(rate: Int): FloatArray =
        WavPcmReader(fixture(rate)).use { r ->
            val all = FloatArray(r.info.frames.toInt())
            val block = FloatArray(2048)
            var p = 0
            while (true) {
                val n = r.read(block)
                if (n == 0) break
                block.copyInto(all, p, 0, n)
                p += n
            }
            all
        }

    private fun decode(pcm: FloatArray, rate: Int, chunk: Int = 2048): List<AprsEvent.Packet> {
        val engine = AprsEngine()
        val source = PacketSource("fixture", "one", rate)
        val out = ArrayList<AprsEvent.Packet>()
        var p = 0
        while (p < pcm.size) {
            val n = minOf(chunk, pcm.size - p)
            out.addAll(
                engine
                    .process(pcm.copyOfRange(p, p + n), n, p.toLong(), source)
                    .filterIsInstance<AprsEvent.Packet>()
            )
            p += n
        }
        engine.finish()
        return out
    }

    @Test
    fun externalDireWolfFullChainAtThreeRates() {
        for (rate in listOf(44100, 48000, 64000)) {
            val packets = decode(read(rate), rate)
            assertEquals(
                8,
                packets.size,
                "rate=$rate payloads=${packets.map {it.frame.copyInformation().toString(Charsets.US_ASCII)}}",
            )
            val expectedWire =
                File("src/test/resources/decoders/aprs/expected-wire.hex").readLines()
            assertEquals(
                expectedWire,
                packets.map { p ->
                    p.frame.copyWire().joinToString("") { "%02x".format(it.toInt() and 255) }
                },
            )
            val first = packets[0]
            assertEquals("WB4APR-9", first.frame.source.text)
            assertEquals("APRS", first.frame.destination.text)
            assertEquals(listOf("WIDE1-1", "WIDE2-1"), first.frame.digipeaters.map { it.text })
            assertEquals(listOf(true, false), first.frame.digipeaters.map { it.highBit })
            assertEquals(3, first.frame.control)
            assertEquals(240, first.frame.pid)
            assertEquals(
                "!4903.50N/07201.75W>Porto test ~~~~~",
                first.frame.copyInformation().toString(Charsets.US_ASCII),
            )
            val p = assertIs<AprsReport.Position>(first.report)
            assertEquals(49 + 3.5 / 60, p.latitude, 1e-9)
            assertEquals(-(72 + 1.75 / 60), p.longitude, 1e-9)
            assertNull(first.receptionUtcMillis)
            assertIs<AprsReport.Status>(packets[1].report)
            assertEquals(AprsReport.Message("CT2XYZ", "Hello from Porto", "42"), packets[2].report)
            assertEquals(MessageKind.ACK, assertIs<AprsReport.Message>(packets[3].report).kind)
            assertEquals(
                "011230z",
                assertIs<AprsReport.Position>(packets[4].report).payloadTimestamp,
            )
            assertEquals(90.0, assertIs<AprsReport.Position>(packets[5].report).latitude)
            assertIs<AprsReport.Unsupported>(packets[6].report)
            assertIs<AprsReport.Unsupported>(packets[7].report)
        }
    }

    @Test
    fun arbitraryChunkingHasIdenticalWireAndSourceTicks() {
        val pcm = read(64000)
        val base = decode(pcm, 64000)
        for (chunk in listOf(1, 7, 53, 101, 8192)) {
            val other = decode(pcm, 64000, chunk)
            assertEquals(
                base.map { it.observedFlagEndSample },
                other.map { it.observedFlagEndSample },
            )
            assertEquals(
                base.map { it.frame.copyWire().toList() },
                other.map { it.frame.copyWire().toList() },
            )
        }
    }

    @Test
    fun validationIsAtomicAndEofDoesNotManufacturePackets() {
        val source = PacketSource("a", "b", 64000)
        val engine = AprsEngine()
        val block = read(64000).copyOfRange(0, 1024)
        engine.process(block, block.size, 0, source)
        assertFailsWith<IllegalArgumentException> {
            engine.process(floatArrayOf(0f, Float.NaN), 2, 1024, source)
        }
        assertFailsWith<IllegalArgumentException> {
            engine.process(floatArrayOf(0f), 1, Long.MAX_VALUE, source)
        }
        assertFailsWith<ArithmeticException> {
            engine.process(
                floatArrayOf(0f),
                1,
                1024,
                source.copy(sampleZeroUtcMillis = Long.MAX_VALUE),
            )
        }
        val next = engine.process(block, block.size, 1024, source)
        assertTrue(next.isEmpty())
        assertEquals(2048L, engine.finish().nextSample)
        assertFailsWith<IllegalStateException> { engine.process(block, block.size, 2048, source) }
    }

    @Test
    fun finiteNoiseAndSilenceNeverInventPackets() {
        val rng = java.util.Random(349)
        for (rate in listOf(8000, 48000, 64000, 96000)) {
            assertTrue(
                decode(FloatArray(rate * 3) { (rng.nextGaussian() * .2).toFloat() }, rate).isEmpty()
            )
            assertTrue(decode(FloatArray(rate), rate).isEmpty())
        }
    }

    @Test
    fun sourceGapDoesNotJoinPartialFramesAndReacquires() {
        val rate = 64000
        val pcm = read(rate)
        val base = decode(pcm, rate)
        val cut = base.first().observedFlagEndSample.toInt() - 3000
        val engine = AprsEngine()
        val source = PacketSource("live", "segment", rate)
        val out = ArrayList<AprsEvent>()
        var p = 0
        while (p < pcm.size) {
            val n = minOf(1000, pcm.size - p, if (p < cut) cut - p else 1000)
            out.addAll(
                engine.process(
                    pcm.copyOfRange(p, p + n),
                    n,
                    p.toLong(),
                    source,
                    if (p == cut) "Lost input" else null,
                )
            )
            p += n
        }
        val packets = out.filterIsInstance<AprsEvent.Packet>()
        assertEquals(7, packets.size)
        assertTrue(packets.none { it.frame.source.text == "WB4APR-9" })
        assertTrue(out.filterIsInstance<AprsEvent.Gap>().any { it.reason == "Lost input" })
    }

    @Test
    fun signalImpairmentsAndPolarity() {
        val pcm = read(48000)
        val rng = java.util.Random(1)
        val impaired =
            FloatArray(pcm.size) { -pcm[it] * .5f + .13f + (rng.nextGaussian() * .025).toFloat() }
        assertEquals(8, decode(impaired, 48000).size)
        // Play external audio with +-0.5% source-clock error (interpolation is test-only).
        for (factor in listOf(.995, 1.005)) {
            val warped =
                FloatArray((pcm.size / factor).toInt()) { i ->
                    val at = i * factor
                    val j = at.toInt()
                    val f = at - j
                    (pcm[j.coerceAtMost(pcm.lastIndex)] * (1 - f) +
                            pcm[(j + 1).coerceAtMost(pcm.lastIndex)] * f)
                        .toFloat()
                }
            assertEquals(8, decode(warped, 48000).size, "clock factor $factor")
        }
    }

    @Test
    fun reducerKeepsPositionAgeAcrossMessagesAndBoundsIdentities() {
        val packets = decode(read(48000), 48000)
        val store = AprsStations(2)
        store.accept(packets[4])
        store.accept(
            packets[1].copy(observedFlagEndSample = packets[4].observedFlagEndSample + 100)
        )
        val station = store.snapshot().single()
        assertSame(packets[4], station.lastPosition)
        assertIs<AprsReport.Status>(station.lastPacket.report)
        store.accept(packets[0])
        store.accept(packets[2])
        assertEquals(2, store.snapshot().size)
    }

    @Test
    fun defensiveFrameSnapshotsAndKnownCrcCheck() {
        assertEquals(0x906e, Ax25Frame.crc("123456789".toByteArray()) xor 0xffff)
        val packet = decode(read(48000), 48000).first()
        val wire = packet.frame.copyWire()
        val f = assertNotNull(Ax25Frame.parse(wire))
        wire.fill(0)
        assertEquals("WB4APR-9", f.source.text)
        assertNull(Ax25Frame.parse(wire))
        val damaged = f.copyWire()
        damaged[15] = (damaged[15].toInt() xor 1).toByte()
        assertNull(Ax25Frame.parse(damaged))
    }

    @Test
    fun externalToneOffsetFixture() {
        val file = File("src/test/resources/decoders/aprs/direwolf-tone-offset.wav")
        val engine = AprsEngine()
        var count = 0
        WavPcmReader(file).use { reader ->
            val pcm = FloatArray(2048)
            val source = PacketSource("tone-offset", "one", reader.info.sampleRate)
            while (true) {
                val first = reader.positionFrames
                val n = reader.read(pcm)
                if (n == 0) break
                count +=
                    engine.process(pcm, n, first, source).filterIsInstance<AprsEvent.Packet>().size
            }
        }
        assertEquals(8, count)
    }

    @Test
    fun protocolParserBoundariesAndTimestampSeparation() {
        fun parse(text: String) = AprsParser.parseInformation(text.toByteArray())
        // APRS101 uncompressed-position example, independently specified coordinates.
        val report = assertIs<AprsReport.Position>(parse("!4903.50N/07201.75W-Test"))
        assertEquals(49.05833333333333, report.latitude, 1e-9)
        for (text in
            listOf(
                "!4903.  N/07201.  W-Test",
                "!4903.50X/07201.75W-Test",
                "!9000.01N/18000.00E-Test",
                "@329999z4903.50N/07201.75W-Test",
                "!4903.50N/07260.00W-Test",
                "!4903.50N/07201.75W-Test\n",
            )) assertIs<AprsReport.Unsupported>(parse(text))
        assertIs<AprsReport.Unsupported>(parse("/5L!!<*e7>7P[")) // compressed deliberately deferred
        assertIs<AprsReport.Unsupported>(parse(";OBJECT   *011230z4903.50N/07201.75W-Test"))
        assertIs<AprsReport.Unsupported>(parse(":CT1ABC   :ack"))
        assertEquals("Hello", assertIs<AprsReport.Message>(parse(":CT1ABC   :Hello")).text)
        assertEquals(AprsReport.Status("Test", "011230z"), parse(">011230zTest"))
        assertIs<AprsReport.Unsupported>(parse(">329999zInvalid"))
        assertIs<AprsReport.Message>(parse(":CT1ABC   :" + "A".repeat(67) + "{12345"))
        assertIs<AprsReport.Unsupported>(parse(":CT1ABC   :" + "A".repeat(68)))
    }

    @Test
    fun sourceUtcAndRetuneCarryExplicitProvenance() {
        val pcm = read(64000)
        val source = PacketSource("live", "s1", 64000, 144_000_000, 800_000, 1_700_000_000_000)
        val engine = AprsEngine()
        val packets = ArrayList<AprsEvent.Packet>()
        var pos = 0
        while (pos < pcm.size) {
            val n = minOf(2048, pcm.size - pos)
            packets.addAll(
                engine
                    .process(pcm.copyOfRange(pos, pos + n), n, pos.toLong(), source)
                    .filterIsInstance<AprsEvent.Packet>()
            )
            pos += n
        }
        assertEquals(8, packets.size)
        val p = packets.first()
        assertEquals(
            1_700_000_000_000 + p.observedFlagEndSample * 1000 / 64000,
            p.receptionUtcMillis,
        )
        val next =
            engine.process(
                floatArrayOf(0f),
                1,
                0,
                source.copy(segmentId = "retune", channelOffsetHz = 801_000),
            )
        assertIs<AprsEvent.Gap>(next.single())
        assertEquals("retune", (next.single() as AprsEvent.Gap).next?.segmentId)
    }

    @Test
    fun sustainedHostThroughputAndFiniteSourceBounds() {
        val pcm = read(64000)
        val engine = AprsEngine()
        val source = PacketSource("benchmark", "one", 64000)
        val mx =
            java.lang.management.ManagementFactory.getThreadMXBean()
                as? com.sun.management.ThreadMXBean
        val threadId = Thread.currentThread().id
        val allocatedBefore = mx?.getThreadAllocatedBytes(threadId)
        var tick = 0L
        var frames = 0
        val block = FloatArray(2048)
        val start = System.nanoTime()
        repeat(64) {
            var p = 0
            while (p < pcm.size) {
                val n = minOf(block.size, pcm.size - p)
                pcm.copyInto(block, 0, p, p + n)
                frames +=
                    engine.process(block, n, tick, source).filterIsInstance<AprsEvent.Packet>().size
                p += n
                tick += n
            }
        }
        val elapsed = (System.nanoTime() - start) / 1e9
        val duration = tick / 64000.0
        val allocated =
            allocatedBefore?.let { before -> mx?.getThreadAllocatedBytes(threadId)?.minus(before) }
        println(
            "APRS host benchmark: sourceSeconds=$duration wallSeconds=$elapsed realtimeRatio=${elapsed/duration} frames=$frames blockSamples=2048 threadAllocatedBytes=$allocated"
        )
        assertEquals(512, frames)
        assertEquals(tick, engine.finish().nextSample)
    }

    @Test
    fun existingNativeNfmTapFeedsTheSameAprsChain() {
        val expected = File("src/test/resources/decoders/aprs/expected-wire.hex").readLines()
        for (rate in listOf(1024000, 2048000)) {
            val file = File("src/test/resources/decoders/aprs/nfm-$rate.wav")
            val engine = AprsEngine()
            val frames = ArrayList<String>()
            WavPcmReader(file).use { r ->
                val block = FloatArray(2048)
                val source = PacketSource("native-$rate", "one", 64000, 144_800_000, 0)
                while (true) {
                    val first = r.positionFrames
                    val n = r.read(block)
                    if (n == 0) break
                    frames.addAll(
                        engine
                            .process(block, n, first, source)
                            .filterIsInstance<AprsEvent.Packet>()
                            .map { p ->
                                p.frame.copyWire().joinToString("") {
                                    "%02x".format(it.toInt() and 255)
                                }
                            }
                    )
                }
            }
            engine.finish()
            assertEquals(expected, frames, "Native input rate $rate")
        }
    }
}
