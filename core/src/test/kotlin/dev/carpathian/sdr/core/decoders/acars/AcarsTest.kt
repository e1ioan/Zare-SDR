package dev.carpathian.sdr.core.decoders.acars

import dev.carpathian.sdr.core.decoders.*
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.*
import kotlin.random.Random
import kotlin.test.*
import org.junit.Test

class AcarsTest {
    private val resources =
        File("core/src/test/resources/decoders/acars").let {
            if (it.exists()) it else File("src/test/resources/decoders/acars")
        }

    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it.toInt() and 255) }

    private fun expected(channel: Int) =
        File(resources, "oracle-expected.txt")
            .readLines()
            .filter { it.startsWith("$channel ") }
            .map { it.split(' ')[2] }
            .sorted()

    private fun payload(r: AcarsBlock) =
        hex(
            r.rawBytes
                .copyOfRange(1, r.rawBytes.size - 3)
                .map { (it.toInt() and 127).toByte() }
                .toByteArray()
        )

    private fun recording(channel: Int): FloatArray {
        val b =
            ByteBuffer.wrap(File(resources, "acarsdec-test.wav").readBytes())
                .order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(12000, b.getInt(24))
        assertEquals(4, b.getShort(22).toInt())
        b.position(12)
        while (true) {
            val tag = ByteArray(4)
            b.get(tag)
            val size = b.int
            if (String(tag, Charsets.US_ASCII) == "data") {
                return FloatArray(size / 8) {
                    val start = b.position()
                    val x = b.getShort(start + channel * 2) / 32768f
                    b.position(start + 8)
                    x
                }
            }
            b.position(b.position() + size + (size and 1))
        }
    }

    private fun decode(
        x: FloatArray,
        rate: Int,
        chunk: Int = 1024,
        first: Long = 0,
    ): List<AcarsBlock> {
        val e = AcarsEngine()
        val out = ArrayList<AcarsBlock>()
        var n = 0
        val c = PacketClock("fixture", "one", rate)
        while (n < x.size) {
            val k = minOf(chunk, x.size - n)
            out += e.process(x.copyOfRange(n, n + k), k, first + n, c)
            n += k
        }
        out += e.finish()
        return out
    }

    private fun wire(
        body: String = "S01ATEST01HELLO",
        blockId: Char = '1',
        terminator: Int = 3,
    ): ByteArray {
        val plain = "2.N123AB\u0015H1$blockId\u0002$body" + terminator.toChar()
        val b =
            plain
                .map {
                    val v = it.code
                    (v or if (Integer.bitCount(v) % 2 == 0) 128 else 0).toByte()
                }
                .toByteArray()
        val crc = AcarsBlock.crc(b)
        return byteArrayOf(1) + b + byteArrayOf(crc.toByte(), (crc ushr 8).toByte(), 0x7f)
    }

    private fun synth(
        wire: ByteArray,
        rate: Int,
        ppm: Double = 0.0,
        noise: Double = 0.0,
        amplitude: Double = 0.5,
    ): FloatArray {
        val bytes =
            ByteArray(20) { 0xff.toByte() } + byteArrayOf(0xab.toByte(), 0x2a, 0x16, 0x16) + wire
        val high = ArrayList<Boolean>()
        var previous = 1
        for (b in bytes) for (k in 0..7) {
            val bit = (b.toInt() ushr k) and 1
            high += bit == previous
            previous = bit
        }
        val bitRate = 2400 * (1 + ppm / 1e6)
        val phase = DoubleArray(high.size + 1)
        for (i in high.indices) phase[i + 1] = phase[i] + if (high[i]) 2 * PI else PI
        val rng = Random(42)
        return FloatArray(ceil((0.12 + high.size / bitRate + 0.03) * rate).toInt()) { n ->
            val t = (n.toDouble() / rate - 0.12) * bitRate
            val i = floor(t).toInt()
            val v =
                if (i in high.indices)
                    amplitude * sin(phase[i] + (if (high[i]) 2 * PI else PI) * (t - i))
                else 0.0
            (v + noise * (rng.nextDouble() * 2 - 1)).toFloat()
        }
    }

    @Test
    fun independentRecordingMatchesUnmodifiedOracle() {
        for (channel in 0..3) {
            val actual = decode(recording(channel), 12000)
            assertEquals(expected(channel), actual.map(::payload).sorted(), "channel $channel")
            assertTrue(
                actual.all {
                    it.source.sampleZeroUtcMillis == null &&
                        it.observedSample < recording(channel).size
                }
            )
        }
    }

    @Test
    fun independentRecordingArbitraryChunksAndSourceIndices() {
        val x = recording(1)
        for (chunk in listOf(1, 7, 31, 997, 8192)) {
            val a = decode(x, 12000, chunk, 9_000_000_000L)
            assertEquals(expected(1), a.map(::payload).sorted())
            assertTrue(a.all { it.observedSample in 9_000_000_000L until 9_000_000_000L + x.size })
        }
    }

    @Test
    fun ratesDriftNoiseAndLevel() {
        for (r in AcarsEngine.RATES) for (ppm in listOf(-300.0, 0.0, 300.0)) {
            val w = wire()
            val x = synth(w, r, ppm, noise = 0.015, amplitude = 0.2)
            assertEquals(
                listOf(hex(w)),
                decode(x, r, 127).map { hex(it.rawBytes) },
                "$r Hz $ppm ppm",
            )
        }
        val x = synth(wire(), 64000, amplitude = 0.001)
        assertEquals(1, decode(x, 64000).size)
        assertEquals(1, decode(FloatArray(x.size) { -x[it] }, 64000).size)
    }

    @Test
    fun strictProtocolFieldsAndOwnership() {
        assertEquals(0x2189, AcarsBlock.crc("123456789".toByteArray()))
        val w = wire(terminator = 0x17)
        val c = PacketClock("a", "b", 64000)
        val r = assertNotNull(AcarsBlock.parse(w, c, 100))
        assertEquals(".N123AB", r.address)
        assertEquals(0x15, r.acknowledgement)
        assertEquals("H1", r.label)
        assertEquals("S01A", r.messageNumber)
        assertEquals("TEST01", r.flightId)
        assertEquals("HELLO", r.text)
        assertTrue(r.moreBlocks)
        assertTrue(r.downlink)
        val copy = r.rawBytes
        copy.fill(0)
        w.fill(0)
        assertEquals(1, r.rawBytes[0].toInt())
        val u = assertNotNull(AcarsBlock.parse(wire(blockId = 'A'), c, 100))
        assertNull(u.flightId)
        assertNull(u.messageNumber)
        assertEquals("S01ATEST01HELLO", u.text)
        for (at in 1 until u.rawBytes.size - 1) {
            val damaged = u.rawBytes
            damaged[at] = (damaged[at].toInt() xor 1).toByte()
            assertNull(AcarsBlock.parse(damaged, c, 100), "bit damage at $at")
        }
        assertNull(AcarsBlock.parse(ByteArray(300), c, 100))
    }

    @Test
    fun noiseTruncationGapsAndAtomicValidation() {
        val w = wire()
        val x = synth(w, 64000)
        val c = PacketClock("a", "b", 64000)
        assertTrue(decode(x.copyOf(x.size - 3000), 64000).isEmpty())
        val rng = Random(456)
        assertTrue(decode(FloatArray(64000) { rng.nextFloat() - .5f }, 64000).isEmpty())
        assertTrue(decode(FloatArray(64000), 64000).isEmpty())
        val e = AcarsEngine()
        val split = x.size * 3 / 4 // inside the block, after preamble/sync
        val prefix = x.copyOfRange(0, split)
        var at = 0
        while (at < split) {
            val n = minOf(8192, split - at)
            e.process(prefix.copyOfRange(at, at + n), n, at.toLong(), c)
            at += n
        }
        assertFailsWith<IllegalArgumentException> {
            e.process(floatArrayOf(Float.NaN), 1, split.toLong(), c)
        }
        assertFailsWith<ArithmeticException> { e.process(floatArrayOf(0f), 1, Long.MAX_VALUE, c) }
        val tail = ArrayList<AcarsBlock>()
        at = split
        while (at < x.size) {
            val n = minOf(8192, x.size - at)
            tail += e.process(x.copyOfRange(at, at + n), n, at.toLong(), c)
            at += n
        }
        assertEquals(1, tail.size) // invalid input did not corrupt the in-progress block
        for (changeSegment in listOf(false, true)) {
            e.reset()
            at = 0
            while (at < split) {
                val n = minOf(8192, split - at)
                e.process(x.copyOfRange(at, at + n), n, at.toLong(), c)
                at += n
            }
            val other = if (changeSegment) PacketClock("a", "new", 64000) else c
            val after = ArrayList<AcarsBlock>()
            at = split
            while (at < x.size) {
                val n = minOf(8192, x.size - at)
                after += e.process(x.copyOfRange(at, at + n), n, at.toLong() + 1, other)
                at += n
            }
            after += e.finish()
            assertTrue(after.isEmpty(), "Partial blocks must not cross source/clock gaps")
        }
    }

    @Test
    fun workerCopiesInputAndFinishesWithoutPadding() {
        val x = synth(wire(), 12000)
        assertTrue(x.size < 8192)
        val gate = CountDownLatch(1)
        val release = CountDownLatch(1)
        val w =
            AcarsWorker(
                beforePublish = {
                    gate.countDown()
                    check(release.await(3, TimeUnit.SECONDS))
                }
            )
        val c = PacketClock("a", "b", 12000)
        assertTrue(w.offer(FloatArray(64), 64, 0, c))
        assertTrue(gate.await(3, TimeUnit.SECONDS))
        assertTrue(w.offer(x, x.size, 64, c))
        x.fill(0f)
        w.finish()
        release.countDown()
        assertTrue(w.awaitClosed(3000))
        assertNull(w.failure)
        val out = w.drain()
        assertEquals(1, out.filterIsInstance<PacketOutput.Data>().size)
        assertEquals(PacketOutput.End, out.last())
        w.close()
    }

    @Test
    fun stalePublicationOverflowAndCancellation() {
        val gate = CountDownLatch(1)
        val release = CountDownLatch(1)
        val w =
            AcarsWorker(
                2,
                beforePublish = {
                    gate.countDown()
                    check(release.await(3, TimeUnit.SECONDS))
                },
            )
        val x = synth(wire(), 12000)
        val c = PacketClock("a", "b", 12000)
        assertTrue(w.offer(x, x.size, 0, c))
        assertTrue(gate.await(3, TimeUnit.SECONDS))
        var at = x.size.toLong()
        repeat(2) {
            assertTrue(w.offer(x, x.size, at, c))
            at += x.size
        }
        assertFalse(w.offer(x, x.size, at, c))
        assertEquals(1, w.droppedBlocks)
        release.countDown()
        w.finish()
        assertTrue(w.awaitClosed(3000))
        assertNull(w.failure)
        assertTrue(w.drain().none { it is PacketOutput.Data })
        w.close()
        val gate2 = CountDownLatch(1)
        val release2 = CountDownLatch(1)
        val closed =
            AcarsWorker(
                beforePublish = {
                    gate2.countDown()
                    release2.await(3, TimeUnit.SECONDS)
                }
            )
        closed.offer(x, x.size, 0, c)
        assertTrue(gate2.await(3, TimeUnit.SECONDS))
        closed.close()
        release2.countDown()
        assertTrue(closed.awaitClosed(3000))
        assertTrue(closed.drain().isEmpty())
    }

    @Test
    fun concatenatedReceptionsAreNotDeduplicated() {
        val x = synth(wire(), 12000)
        assertEquals(2, decode(x + x, 12000).size)
    }

    @Test
    fun eofUsesOnlyObservedSymbolSupportAndNeverRepeatsOutput() {
        val w = wire()
        val x = synth(w, 64000)
        val boundary = ceil((0.12 + (24 + w.size) * 8 / 2400.0) * 64000).toInt()
        var flushed = false
        for (cut in boundary - 4..boundary + 7) {
            val e = AcarsEngine()
            val out = ArrayList<AcarsBlock>()
            val c = PacketClock("eof", "one", 64000)
            var n = 0
            while (n < cut) {
                val k = minOf(8192, cut - n)
                out += e.process(x.copyOfRange(n, n + k), k, n.toLong(), c)
                n += k
            }
            val tail = e.finish()
            if (tail.isNotEmpty()) flushed = true
            assertTrue((out + tail).all { it.observedSample < cut })
            assertTrue((out + tail).size <= 1)
            assertTrue(e.finish().isEmpty())
        }
        assertTrue(
            flushed,
            "At least one fully supported delayed decision should be drained at EOF",
        )
    }
}
