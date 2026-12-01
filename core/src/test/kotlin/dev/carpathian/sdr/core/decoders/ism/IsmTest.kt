package dev.carpathian.sdr.core.decoders.ism

import dev.carpathian.sdr.core.decoders.*
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*
import org.junit.Test

class IsmTest {
    private val path = File("src/test/resources/decoders/ism")

    private fun clock(rate: Int = 1024000, segment: String = "0") =
        IqClock("fixture", segment, rate, 433920000)

    private fun bits(h: String, n: Int) =
        IsmBits(h.chunked(2).map { it.toInt(16).toByte() }.toByteArray(), n)

    private fun family(name: String) =
        when (name) {
            "nexus" -> IsmFamily.NEXUS
            "rubicson" -> IsmFamily.RUBICSON
            "bresser" -> IsmFamily.BRESSER_3CH
            else -> IsmFamily.FINE_OFFSET
        }

    private val vectors
        get() = File(path, "vectors.tsv").readLines().map { it.split('\t') }.associateBy { it[0] }

    private fun vector(
        name: String,
        change: ((ByteArray) -> Unit)? = null,
        reps: Int? = null,
    ): List<IsmReading> {
        val p = vectors.getValue(name)
        val b = bits(p[2], p[1].toInt()).copyBytes()
        change?.invoke(b)
        return IsmProtocol.decode(
            family(name),
            List(reps ?: p[3].toInt()) { IsmBits(b, p[1].toInt()) },
        )
    }

    private fun decode(
        file: String,
        chunk: Int = 16384,
        transform: ((ByteArray) -> Unit)? = null,
    ): List<IsmEvent> {
        val b = File(path, file).readBytes()
        transform?.invoke(b)
        val rate = file.substringAfterLast('-').substringBefore('.').toInt()
        val e = IsmIqEngine()
        val out = ArrayList<IsmEvent>()
        var at = 0
        while (at < b.size / 2) {
            val n = minOf(chunk, b.size / 2 - at)
            out += e.process(b.copyOfRange(at * 2, (at + n) * 2), n, at.toLong(), clock(rate))
            at += n
        }
        out += e.finish()
        return out
    }

    private fun expected(r: IsmReading, p: List<String>, offset: Int) {
        assertEquals(p[offset], r.model)
        assertEquals(p[offset + 1].toInt(), r.deviceId)
        assertEquals(p[offset + 2].takeUnless { it == "-" }?.toInt(), r.channel)
        assertEquals(p[offset + 3].toDouble(), checkNotNull(r.temperatureCelsius), .0001)
        assertEquals(p[offset + 4].takeUnless { it == "-" }?.toInt(), r.humidityPercent)
        assertEquals(p[offset + 5].takeUnless { it == "-" }?.let { it == "1" }, r.batteryOk)
    }

    @Test
    fun allIndependentProtocolVectors() {
        for ((name, p) in vectors) {
            val r = vector(name).single()
            expected(r, p, 4)
        }
    }

    @Test
    fun capturedIqAtBothActualRatesMatchesOracle() {
        for (p in File(path, "expected.tsv").readLines().map { it.split('\t') }) {
            val out = decode(p[0]).filterIsInstance<IsmEvent.Reading>()
            assertEquals(1, out.size, p[0])
            expected(out.single().reading, p, 1)
        }
    }

    @Test
    fun incompatibleRosenborgIsNotMisreportedAsWh5() {
        assertTrue(decode("wh5-1024000.cu8").none { it is IsmEvent.Reading })
    }

    @Test
    fun crcAndChecksumCorruptionRejected() {
        for (name in listOf("rubicson", "bresser", "wh2", "wh2a", "wh5-positive", "tfa-positive")) {
            val p = vectors.getValue(name)
            val n =
                when (name) {
                    "rubicson" -> 36
                    "bresser" -> 40
                    else -> p[1].toInt()
                }
            for (bit in 0 until n) assertTrue(
                vector(
                        name,
                        { b -> b[bit / 8] = (b[bit / 8].toInt() xor (128 ushr (bit % 8))).toByte() },
                    )
                    .isEmpty(),
                "$name bit $bit",
            )
        }
    }

    @Test
    fun nexusRequiresRepeatedMatchingPacketsAndWeakerIntegrity() {
        assertTrue(vector("nexus", reps = 1).isEmpty())
        assertTrue(vector("nexus", reps = 2).isEmpty())
        val r = vector("nexus", reps = 3).single()
        assertEquals(IsmIntegrity.REPEATED_NO_CHECKSUM, r.integrity)
        // Repeated corruption cannot be detected by a nonexistent checksum.
        assertEquals(
            IsmIntegrity.REPEATED_NO_CHECKSUM,
            vector("nexus", { it[2] = (it[2].toInt() xor 1).toByte() }).single().integrity,
        )
    }

    @Test
    fun crcProtocolWinsOverNexusOverlap() {
        val p = vectors.getValue("rubicson")
        val raw = bits(p[2], p[1].toInt())
        assertTrue(IsmProtocol.decode(IsmFamily.NEXUS, List(4) { raw }).isEmpty())
        assertEquals(
            IsmIntegrity.CRC8,
            IsmProtocol.decode(IsmFamily.RUBICSON, List(4) { raw }).single().integrity,
        )
    }

    @Test
    fun repeatedFamiliesNeedThreeAgreementAndAllowKnownTrailingBits() {
        for (name in listOf("rubicson", "bresser")) {
            assertTrue(vector(name, reps = 2).isEmpty())
            assertEquals(3, vector(name, reps = 3).single().repetitions)
        }
        assertEquals(38, vector("rubicson").single().bits.bitCount)
        assertEquals(41, vector("bresser").single().bits.bitCount)
    }

    @Test
    fun unknownHumidityAndBatteryStayUnknown() {
        val wh = vector("wh2").single()
        assertNull(wh.batteryOk)
        assertNull(wh.channel)
        val tfa = vector("tfa-positive").single()
        assertNull(tfa.humidityPercent)
        assertEquals(true, tfa.batteryOk)
    }

    @Test
    fun celsiusConversionAndTemperatureEncodings() {
        assertEquals(
            (64.8 - 32) * 5 / 9,
            checkNotNull(vector("bresser").single().temperatureCelsius),
            1e-8,
        )
        assertEquals(25.6, checkNotNull(vector("wh5-positive").single().temperatureCelsius), 1e-8)
        assertEquals(20.3, checkNotNull(vector("tfa-positive").single().temperatureCelsius), 1e-8)
    }

    @Test
    fun bitsAndRawWireAreOwnedAndBoundsChecked() {
        val b = byteArrayOf(0x80.toByte())
        val w = IsmBits(b, 1)
        b[0] = 0
        w.copyBytes()[0] = 0
        assertEquals(1, w.bits(0, 1))
        assertFailsWith<IllegalArgumentException> { IsmBits(byteArrayOf(1), 1) }
        assertFailsWith<IllegalArgumentException> { IsmBits(byteArrayOf(), 0) }
        assertFailsWith<IllegalArgumentException> { w.bits(0, 2) }
        assertFailsWith<IllegalArgumentException> { w.bits(Int.MAX_VALUE, 24) }
        assertFailsWith<IllegalArgumentException> {
            IsmProtocol.decode(IsmFamily.NEXUS, List(33) { w })
        }
    }

    @Test
    fun noRepeatSplicingAcrossDifferentPayloads() {
        val p = vectors.getValue("nexus")
        val a = bits(p[2], 36)
        val b = a.copyBytes()
        b[2] = (b[2].toInt() xor 1).toByte()
        assertTrue(IsmProtocol.decode(IsmFamily.NEXUS, listOf(a, a, IsmBits(b, 36))).isEmpty())
    }

    @Test
    fun chunkAndIqOrderInvariance() {
        val file = "rubicson-1024000.cu8"
        val normal = decode(file).filterIsInstance<IsmEvent.Reading>()
        for (n in listOf(7, 2047)) {
            val other = decode(file, n).filterIsInstance<IsmEvent.Reading>()
            assertEquals(normal.map { it.observedSample }, other.map { it.observedSample })
            assertEquals(normal.map { it.reading.bits.hex }, other.map { it.reading.bits.hex })
        }
        val swapped =
            decode(
                    file,
                    transform = { b ->
                        for (i in b.indices step 2) {
                            val t = b[i]
                            b[i] = b[i + 1]
                            b[i + 1] = t
                        }
                    },
                )
                .filterIsInstance<IsmEvent.Reading>()
        assertEquals(
            normal.map { it.reading.model to it.reading.temperatureCelsius },
            swapped.map { it.reading.model to it.reading.temperatureCelsius },
        )
    }

    @Test
    fun finiteEofDoesNotManufactureMissingPulseOrGap() {
        val b = File(path, "wh2-1024000.cu8").readBytes()
        val e = IsmIqEngine()
        val out = ArrayList<IsmEvent>()
        val limit = 150000
        var at = 0
        while (at < limit) {
            val n = minOf(16384, limit - at)
            out += e.process(b.copyOfRange(at * 2, (at + n) * 2), n, at.toLong(), clock())
            at += n
        }
        out += e.finish()
        assertTrue(out.none { it is IsmEvent.Reading })
        assertEquals(limit.toLong(), (out.last() as IsmEvent.End).nextSample)
        assertFailsWith<IllegalStateException> { e.process(b, 1, limit.toLong(), clock()) }
    }

    @Test
    fun sourceGapCannotJoinIncompleteReading() {
        val b = File(path, "wh2-1024000.cu8").readBytes()
        val split = 150000
        val e = IsmIqEngine()
        val out = ArrayList<IsmEvent>()
        var at = 0
        while (at < b.size / 2) {
            val end = if (at < split) split else b.size / 2
            val n = minOf(16384, end - at)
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
        assertTrue(out.none { it is IsmEvent.Reading })
    }

    @Test
    fun malformedBlocksRejectedAtomically() {
        val e = IsmIqEngine()
        val b = ByteArray(32768)
        val c = clock()
        assertFailsWith<IllegalArgumentException> { e.process(b, 0, 0, c) }
        assertFailsWith<IllegalArgumentException> { e.process(b, 16385, 0, c) }
        assertFailsWith<IllegalArgumentException> { e.process(b, 1, -1, c) }
        assertFailsWith<IllegalArgumentException> { e.process(b, 1, Long.MAX_VALUE, c) }
        assertFailsWith<IllegalArgumentException> {
            e.process(b, 1, 0, c.copy(sampleRate = 250000))
        }
        assertFailsWith<IllegalArgumentException> {
            e.process(b, 1, 0, c.copy(hardwareCenterHz = 871000000))
        }
        assertFailsWith<ArithmeticException> {
            e.process(b, 1, 1024000, c.copy(sampleZeroUtcMillis = Long.MAX_VALUE))
        }
        assertTrue(e.process(b, 1, 0, c).single() is IsmEvent.Gap)
    }

    @Test
    fun sourceClocksAndDelayAreTruthful() {
        val r = decode("wh2-2048000.cu8").filterIsInstance<IsmEvent.Reading>().single()
        assertEquals(2048000, r.source.sampleRate)
        assertEquals(433920000, r.source.hardwareCenterHz)
        assertNull(r.source.utcMillis(r.observedSample))
        assertTrue(r.signalSampleTwice > 0 && r.signalSampleTwice < 2 * r.observedSample)
    }

    @Test
    fun pureNoiseAndConstantCarrierNeverBecomeSensors() {
        val e = IsmIqEngine()
        val random = java.util.Random(433)
        val b = ByteArray(32768)
        val out = ArrayList<IsmEvent>()
        repeat(64) {
            random.nextBytes(b)
            out += e.process(b, 16384, it * 16384L, clock())
        }
        out += e.finish()
        assertTrue(out.none { it is IsmEvent.Reading })
        val dc = IsmIqEngine()
        val carrier = ByteArray(32768) { 200.toByte() }
        repeat(16) {
            assertTrue(
                dc.process(carrier, 16384, it * 16384L, clock()).none { it is IsmEvent.Reading }
            )
        }
        dc.close()
    }

    private fun event(name: String = "nexus", tick: Long = 0, segment: String = "0") =
        IsmEvent.Reading(clock(segment = segment), tick, tick * 2, vector(name).single())

    @Test
    fun stateHistoryAndDeviceBounds() {
        val t = IsmSensorTable(1, 2)
        t.accept(event())
        t.accept(event(tick = 1))
        t.accept(event(tick = 2))
        assertEquals(2, t.snapshot().single().history.size)
        t.accept(event("wh2", 3))
        assertEquals("Fineoffset-WH2", t.snapshot().single().model)
    }

    @Test
    fun staleAndSourceChangesPreserveIndependentFieldAge() {
        val t = IsmSensorTable()
        t.accept(event(tick = 100))
        assertNull(t.accept(event(tick = 99)))
        val first = t.snapshot().single()
        val e = event(tick = 200)
        t.accept(e.copy(reading = e.reading.copy(humidityPercent = null, batteryOk = null)))
        val later = t.snapshot().single()
        assertEquals(first.humidityPercent, later.humidityPercent)
        assertEquals(first.batteryOk, later.batteryOk)
        assertEquals(200L, later.temperatureCelsius?.sample)
        t.gap()
        assertTrue(t.snapshot().single().history.isEmpty())
    }

    @Test
    fun longSilenceBreaksHistoryAndClearRemovesReadings() {
        val t = IsmSensorTable()
        t.accept(event())
        t.accept(event(tick = 301L * 1024000))
        assertEquals(1, t.snapshot().single().history.size)
        t.clear()
        assertTrue(t.snapshot().isEmpty())
    }

    @Test
    fun pluginUsesUnchangedIqV4() {
        val d = IsmIqDecoder()
        assertEquals(4, d.apiVersion)
        assertTrue(d.accepts(1024000, 433920000))
        assertTrue(d.accepts(2048000, 433920000))
        assertFalse(d.accepts(2000000, 433920000))
        assertTrue(d.accepts(1024000, 868300000))
        assertFalse(d.accepts(1024000, 870000001))
        d.openWorker().close()
    }

    @Test
    fun workerFinalPublicationSuppressesDecodedOldReading() {
        val sample =
            decode("wh2-1024000.cu8").filterIsInstance<IsmEvent.Reading>().single().observedSample
        val target = (sample / 16384).toInt() + 1
        val count = AtomicInteger()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val done = Semaphore(0)
        val w =
            IsmIqWorker(2) {
                if (count.incrementAndGet() == target) {
                    entered.countDown()
                    release.await(3, TimeUnit.SECONDS)
                }
                done.release()
            }
        val b = File(path, "wh2-1024000.cu8").readBytes()
        try {
            for (i in 0 until target) {
                assertTrue(
                    w.offer(b.copyOfRange(i * 32768, (i + 1) * 32768), 16384, i * 16384L, clock())
                )
                if (i < target - 1) assertTrue(done.tryAcquire(3, TimeUnit.SECONDS))
            }
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            w.reset("Retuned")
            release.countDown()
            w.finish()
            assertTrue(w.awaitClosed(3000))
            assertNull(w.failure)
            assertTrue(w.drain().none { it is IsmEvent.Reading })
        } finally {
            release.countDown()
            w.close()
        }
    }

    @Test
    fun workerOverflowAndCancelStayBounded() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val w =
            IsmIqWorker(2) {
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
            assertTrue(w.drain().none { it is IsmEvent.Reading })
        } finally {
            release.countDown()
            w.close()
        }
    }

    @Test
    fun workerCopiesBorrowedInputAndDrainsFiniteQueue() {
        val done = Semaphore(0)
        val w = IsmIqWorker(2) { done.release() }
        val all = File(path, "wh2-1024000.cu8").readBytes()
        val out = ArrayList<IsmEvent>()
        var at = 0
        try {
            while (at < all.size / 2) {
                val n = minOf(16384, all.size / 2 - at)
                val b = all.copyOfRange(at * 2, (at + n) * 2)
                assertTrue(w.offer(b, n, at.toLong(), clock()))
                b.fill(0)
                assertTrue(done.tryAcquire(3, TimeUnit.SECONDS))
                out += w.drain()
                at += n
            }
            w.finish()
            assertTrue(w.awaitClosed(3000))
            out += w.drain()
            assertNull(w.failure)
            assertEquals(0, w.droppedBlocks)
            assertEquals(1, out.filterIsInstance<IsmEvent.Reading>().size)
            assertTrue(out.last() is IsmEvent.End)
        } finally {
            w.close()
        }
    }
}
