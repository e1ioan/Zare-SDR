package dev.carpathian.sdr.core.decoders.rs41

import dev.carpathian.sdr.core.decoders.*
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*
import org.junit.Test

class Rs41Test {
    private val path = File("src/test/resources/decoders/rs41")

    private fun bytes(h: String) = h.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    private val frames
        get() = File(path, "published.hex").readLines().map(::bytes)

    private fun variant(name: String) =
        bytes(
            File(path, "variants.tsv")
                .readLines()
                .single { it.startsWith("$name\t") }
                .substringAfter('\t')
        )

    private fun clock(rate: Int = 1024000, segment: String = "0") =
        IqClock("iq", segment, rate, 402000000)

    private fun oracle(name: String) =
        File(path, "$name.oracle.tsv")
            .readLines()
            .map { it.split('\t') }
            .associateBy { it[1].toInt() }

    private fun fields(frame: Rs41Frame, p: List<String>) {
        assertEquals(p[0], frame.serial)
        assertEquals(p[1].toInt(), frame.frameNumber)
        val pos = assertNotNull(frame.position)
        assertEquals(p[2].toDouble(), pos.latitude, 0.000006)
        assertEquals(p[3].toDouble(), pos.longitude, 0.000006)
        assertEquals(p[4].toDouble(), pos.ellipsoidAltitudeMetres, .001)
        assertEquals(p[5].toDouble(), pos.horizontalMetresPerSecond, .00001)
        assertEquals(p[6].toDouble(), pos.trackDegrees!!, .00001)
        assertEquals(p[7].toDouble(), pos.verticalMetresPerSecond, .00001)
        assertEquals(p[8].toInt(), pos.satellites)
    }

    private fun audio(
        name: String,
        chunk: Int = 4096,
        invert: Boolean = false,
    ): List<Rs41Event.Frame> {
        val b = File(path, "$name.wav").readBytes()
        val pcm =
            FloatArray(b.size - 44) {
                ((b[it + 44].toInt() and 255) - 128) / 128f * (if (invert) -1 else 1)
            }
        val e = Rs41AudioEngine()
        val out = ArrayList<Rs41Event>()
        var at = 0
        while (at < pcm.size) {
            val n = minOf(chunk, pcm.size - at)
            out +=
                e.process(
                    pcm.copyOfRange(at, at + n),
                    n,
                    at.toLong(),
                    PacketClock("wav", "0", 48000),
                )
            at += n
        }
        out += e.finish()
        return out.filterIsInstance<Rs41Event.Frame>()
    }

    private fun iq(name: String, chunk: Int = 16384): List<Rs41Event> {
        val rate = if ("2048000" in name) 2048000 else 1024000
        val c = clock(rate)
        val e = Rs41IqEngine()
        val out = ArrayList<Rs41Event>()
        val b = File(path, name).readBytes()
        var at = 0
        while (at < b.size / 2) {
            val n = minOf(chunk, b.size / 2 - at)
            out += e.process(b.copyOfRange(at * 2, (at + n) * 2), n, at.toLong(), c)
            at += n
        }
        out += e.finish()
        return out
    }

    @Test
    fun publishedFramesMatchIndependentOracle() {
        val expected = oracle("published")
        for (b in frames) {
            val f = assertNotNull(Rs41Protocol.decode(b))
            fields(f, expected.getValue(f.frameNumber))
        }
    }

    @Test
    fun documentedTwoParityErrorsAreCorrected() {
        val f = assertNotNull(Rs41Protocol.decode(frames[1]))
        assertEquals(listOf(34, 52), f.correctedPositions)
        assertEquals(0, assertNotNull(Rs41Protocol.decode(frames[0])).correctedPositions.size)
    }

    @Test
    fun twelveErrorsPerCodewordAcrossDataAndParity() {
        for (b in frames) {
            val expected = assertNotNull(Rs41Protocol.decode(b)).copyCorrectedBytes()
            for (n in 1..12) {
                val c = expected.copyOf()
                for (channel in 0..1) for (i in 0 until n) {
                    val at = if (i < 6) 8 + 24 * channel + i else 56 + 2 * (i * 7) + channel
                    c[at] = (c[at].toInt() xor (17 + i)).toByte()
                }
                val f = assertNotNull(Rs41Protocol.decode(c))
                assertContentEquals(expected, f.copyCorrectedBytes())
                assertEquals(n * 2, f.correctedPositions.size)
            }
        }
    }

    @Test
    fun uncorrectableFramesAndPaddingRejected() {
        val c = frames[0].copyOf()
        for (i in 0..19) c[56 + 2 * i] = (c[56 + 2 * i].toInt() xor (i + 1)).toByte()
        assertNull(Rs41Protocol.decode(c))
        assertNull(Rs41Protocol.decode(variant("nonzero-shortening")))
    }

    @Test
    fun headerRecoveryIsExplicitAndBounded() {
        val b = frames[0].copyOf()
        b[0] = (b[0].toInt() xor 7).toByte()
        val f = assertNotNull(Rs41Protocol.decode(b))
        assertEquals(3, f.headerCorrectedBits)
        assertContentEquals(b, f.copyReceivedBytes())
        assertContentEquals(frames[0], f.copyCorrectedBytes())
        b[0] = (b[0].toInt() xor 8).toByte()
        assertNull(Rs41Protocol.decode(b))
    }

    @Test
    fun crcOfKnownTextAndWhiteningInvolution() {
        assertEquals(0x29b1, Rs41Protocol.crc("123456789".toByteArray()))
        for (f in frames) assertContentEquals(f, Rs41Protocol.whiten(Rs41Protocol.whiten(f)))
        assertEquals(
            "10b6ca11229612f8",
            Rs41Protocol.whiten(frames[0]).take(8).joinToString("") {
                "%02x".format(it.toInt() and 255)
            },
        )
    }

    @Test
    fun invalidCoreBlocksDoNotInventFields() {
        assertNull(Rs41Protocol.decode(variant("bad-identity-crc")))
        assertNull(Rs41Protocol.decode(variant("invalid-serial")))
        assertNull(Rs41Protocol.decode(variant("bad-tlv-length")))
        for (name in
            listOf("bad-position-crc", "zero-ecef", "no-satellites", "unknown-block")) assertNull(
            assertNotNull(Rs41Protocol.decode(variant(name))).position
        )
        val f = assertNotNull(Rs41Protocol.decode(variant("bad-gps-crc")))
        assertNull(f.gpsTime)
        assertNotNull(f.position)
        assertNull(assertNotNull(Rs41Protocol.decode(variant("no-calibration"))).calibrationIndex)
    }

    @Test
    fun rawAndCalibrationBuffersAreOwned() {
        val b = frames[0]
        val f = assertNotNull(Rs41Protocol.decode(b))
        b.fill(0)
        f.copyCorrectedBytes().fill(0)
        f.copyReceivedBytes().fill(0)
        f.copyCalibrationBytes()!!.fill(0)
        f.blocks.first().copyPayload().fill(0)
        assertEquals("K1930293", f.serial)
        assertEquals(0x86, f.copyCorrectedBytes()[0].toInt() and 255)
        assertTrue(f.copyCalibrationBytes()!!.any { it.toInt() != 0 })
    }

    @Test
    fun gpsPayloadIsNotGuessedUtcAndAltitudeIsEllipsoid() {
        val f = assertNotNull(Rs41Protocol.decode(frames[0]))
        assertEquals(Rs41GpsTime(1800, 131874000), f.gpsTime)
        assertNotNull(f.position)
        assertNull(clock().utcMillis(100))
    }

    @Test
    fun iqBothRatesAndImpairmentsMatchOracle() {
        for (name in listOf("clean-1024000", "clean-2048000", "impaired-1024000")) {
            val fs = iq("$name.cu8").filterIsInstance<Rs41Event.Frame>()
            assertEquals(2, fs.size)
            val expected = oracle(name)
            fs.forEach { fields(it.frame, expected.getValue(it.frame.frameNumber)) }
            assertEquals(listOf(320, 518), fs.map { it.frame.copyCorrectedBytes().size })
            assertTrue(
                fs.all { it.signalSampleTwice >= 0 && it.signalSampleTwice < it.observedSample * 2 }
            )
        }
    }

    @Test
    fun realRecordingsMatchAllRecoveredOracleFields() {
        for ((name, n) in listOf("real-20140717_402MHz" to 11, "real-rs41pre_20150802" to 12)) {
            val fs = audio(name)
            assertEquals(n, fs.size)
            val expected = oracle(name)
            fs.forEach { fields(it.frame, expected.getValue(it.frame.frameNumber)) }
            assertEquals(fs.size, fs.map { it.frame.frameNumber }.toSet().size)
        }
    }

    @Test
    fun originalAudioClockChunkAndPolarityIndependent() {
        val name = "real-rs41pre_20150802"
        val normal = audio(name)
        for ((n, inv) in listOf(127 to false, 2047 to true)) {
            val alternate = audio(name, n, inv)
            assertEquals(
                normal.map { it.frame.frameNumber to it.observedSample },
                alternate.map { it.frame.frameNumber to it.observedSample },
            )
        }
    }

    @Test
    fun iqChunkBoundariesPreserveBytesAndSourceTicks() {
        val normal = iq("impaired-1024000.cu8").filterIsInstance<Rs41Event.Frame>()
        for (n in listOf(7, 2047)) {
            val fs = iq("impaired-1024000.cu8", n).filterIsInstance<Rs41Event.Frame>()
            assertEquals(normal.map { it.observedSample }, fs.map { it.observedSample })
            for ((a, b) in normal.zip(fs)) assertContentEquals(
                a.frame.copyCorrectedBytes(),
                b.frame.copyCorrectedBytes(),
            )
        }
    }

    @Test
    fun malformedInputIsRejectedBeforeStateMutation() {
        val e = Rs41IqEngine()
        val b = ByteArray(32768)
        val c = clock()
        assertFailsWith<IllegalArgumentException> { e.process(b, 0, 0, c) }
        assertFailsWith<IllegalArgumentException> { e.process(b, 16385, 0, c) }
        assertFailsWith<IllegalArgumentException> { e.process(b, 1, -1, c) }
        assertFailsWith<IllegalArgumentException> { e.process(b, 1, Long.MAX_VALUE, c) }
        assertFailsWith<IllegalArgumentException> { e.process(b, 1, 0, c.copy(sampleRate = 48000)) }
        assertFailsWith<IllegalArgumentException> {
            e.process(b, 1, 0, c.copy(hardwareCenterHz = 144800000))
        }
        assertFailsWith<ArithmeticException> {
            e.process(b, 1, 1024000, c.copy(sampleZeroUtcMillis = Long.MAX_VALUE))
        }
        assertTrue(e.process(b, 1, 0, c).single() is Rs41Event.Gap)
    }

    @Test
    fun nonfiniteAudioCannotPoisonFutureInput() {
        val e = Rs41AudioEngine()
        val c = PacketClock("a", "0", 48000)
        assertFailsWith<IllegalArgumentException> { e.process(floatArrayOf(Float.NaN), 1, 0, c) }
        assertFailsWith<IllegalArgumentException> {
            e.process(floatArrayOf(Float.POSITIVE_INFINITY), 1, 0, c)
        }
        assertTrue(e.process(floatArrayOf(0f), 1, 0, c).single() is Rs41Event.Gap)
    }

    @Test
    fun sourceGapNeverJoinsHalfFrames() {
        val b = File(path, "clean-1024000.cu8").readBytes()
        val split = 350000
        val e = Rs41IqEngine()
        var at = 0
        val out = ArrayList<Rs41Event>()
        while (at < b.size / 2) {
            val boundary = if (at < split) split else b.size / 2
            val n = minOf(16384, boundary - at)
            out +=
                e.process(
                    b.copyOfRange(at * 2, (at + n) * 2),
                    n,
                    at.toLong(),
                    clock(segment = if (at < split) "0" else "1"),
                )
            at += n
        }
        out += e.finish()
        assertEquals(
            listOf("K4020244"),
            out.filterIsInstance<Rs41Event.Frame>().map { it.frame.serial },
        )
    }

    @Test
    fun finiteTruncationDoesNotFabricateFrames() {
        val b = File(path, "clean-1024000.cu8").readBytes()
        val e = Rs41IqEngine()
        val limit = 500000
        val out = ArrayList<Rs41Event>()
        var at = 0
        while (at < limit) {
            val n = minOf(16384, limit - at)
            out += e.process(b.copyOfRange(at * 2, (at + n) * 2), n, at.toLong(), clock())
            at += n
        }
        out += e.finish()
        assertTrue(out.none { it is Rs41Event.Frame })
        assertEquals(limit.toLong(), (out.last() as Rs41Event.End).nextSample)
        assertFailsWith<IllegalStateException> { e.process(b, 1, limit.toLong(), clock()) }
    }

    @Test
    fun pureNoiseNeverCreatesSondes() {
        val e = Rs41IqEngine()
        val random = java.util.Random(41)
        val b = ByteArray(32768)
        val out = ArrayList<Rs41Event>()
        repeat(64) {
            random.nextBytes(b)
            out += e.process(b, 16384, it * 16384L, clock())
        }
        out += e.finish()
        assertTrue(out.none { it is Rs41Event.Frame })
    }

    private fun event(b: ByteArray = frames[0], tick: Long = 0, segment: String = "0") =
        Rs41Event.Frame(
            clock(segment = segment),
            tick,
            tick * 2,
            assertNotNull(Rs41Protocol.decode(b)),
        )

    @Test
    fun positionAgeIndependentOfStatusAndGaps() {
        val t = Rs41SondeTable()
        val first = t.accept(event())!!
        val later = t.accept(event(variant("bad-position-crc"), 1024000))!!
        assertEquals(first.position, later.position)
        assertEquals(1024000L, later.lastHeard.sample)
        t.gap()
        assertTrue(t.snapshot().single().trail.isEmpty())
        assertEquals(first.position, t.snapshot().single().position)
    }

    @Test
    fun stateIsBoundedAndOutOfOrderIgnored() {
        val t = Rs41SondeTable(1, 1)
        t.accept(event(tick = 100))
        assertNull(t.accept(event(tick = 99)))
        t.accept(event(tick = 101))
        assertEquals(1, t.snapshot().single().trail.size)
        t.accept(event(frames[1], 102))
        assertEquals(listOf("K4020244"), t.snapshot().map { it.serial })
        assertNull(t.calibrationFragment("K1930293", 50))
    }

    @Test
    fun calibrationBytesAreIsolatedAndMissingIsExplicit() {
        val t = Rs41SondeTable()
        val s = t.accept(event())!!
        assertEquals(1, s.calibrationFragments)
        val index = assertNotNull(Rs41Protocol.decode(frames[0])).calibrationIndex!!
        val data = t.calibrationFragment(s.serial, index)!!
        data.fill(0)
        assertTrue(t.calibrationFragment(s.serial, index)!!.any { it.toInt() != 0 })
        t.clear()
        assertTrue(t.snapshot().isEmpty())
        assertNull(t.calibrationFragment(s.serial, index))
    }

    @Test
    fun longPositionSilenceBreaksTrail() {
        val t = Rs41SondeTable()
        t.accept(event())
        val later = t.accept(event(tick = 31L * 1024000))!!
        assertEquals(1, later.trail.size)
    }

    @Test
    fun pluginUsesExistingIqV4AndDeclaredBand() {
        val p = Rs41IqDecoder()
        assertEquals(4, p.apiVersion)
        assertTrue(p.accepts(1024000, 402000000))
        assertTrue(p.accepts(2048000, 405000000))
        assertFalse(p.accepts(2000000, 402000000))
        assertFalse(p.accepts(1024000, 144800000))
        val w = p.openWorker()
        w.close()
    }

    @Test
    fun workerFinalPublicationRejectsOldFrameAfterReset() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val processed = Semaphore(0)
        val blocks = AtomicInteger()
        val w =
            Rs41IqWorker(2) {
                if (blocks.incrementAndGet() == 40) {
                    entered.countDown()
                    release.await(3, TimeUnit.SECONDS)
                }
                processed.release()
            }
        val b = File(path, "clean-1024000.cu8").readBytes()
        try {
            for (i in 0..39) {
                val chunk = b.copyOfRange(i * 32768, (i + 1) * 32768)
                assertTrue(w.offer(chunk, 16384, i * 16384L, clock()))
                if (i < 39) assertTrue(processed.tryAcquire(3, TimeUnit.SECONDS))
            }
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            w.reset("Retuned")
            release.countDown()
            w.finish()
            assertTrue(w.awaitClosed(3000))
            assertNull(w.failure)
            assertTrue(w.drain().none { it is Rs41Event.Frame })
        } finally {
            release.countDown()
            w.close()
        }
    }

    @Test
    fun workerOverflowAndCancellationRemainBounded() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val w =
            Rs41IqWorker(2) {
                entered.countDown()
                release.await(3, TimeUnit.SECONDS)
            }
        val b = ByteArray(32768)
        try {
            w.offer(b, 16384, 0, clock())
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            for (i in 1..8) w.offer(b, 16384, i * 16384L, clock())
            assertTrue(w.droppedBlocks > 0)
            w.close()
            release.countDown()
            assertTrue(w.awaitClosed(3000))
            assertTrue(w.drain().none { it is Rs41Event.Frame })
        } finally {
            release.countDown()
            w.close()
        }
    }

    @Test
    fun workerCopiesBorrowedInputAndFinishesAcceptedQueue() {
        val processed = Semaphore(0)
        val w = Rs41IqWorker(2) { processed.release() }
        val all = File(path, "clean-1024000.cu8").readBytes()
        val out = ArrayList<Rs41Event>()
        var at = 0
        try {
            while (at < all.size / 2) {
                val n = minOf(16384, all.size / 2 - at)
                val b = all.copyOfRange(at * 2, (at + n) * 2)
                assertTrue(w.offer(b, n, at.toLong(), clock()))
                b.fill(0)
                assertTrue(processed.tryAcquire(3, TimeUnit.SECONDS))
                out += w.drain()
                at += n
            }
            w.finish()
            assertTrue(w.awaitClosed(3000))
            out += w.drain()
            assertNull(w.failure)
            assertEquals(0, w.droppedBlocks)
            assertEquals(2, out.filterIsInstance<Rs41Event.Frame>().size)
            assertTrue(out.last() is Rs41Event.End)
        } finally {
            w.close()
        }
    }
}
