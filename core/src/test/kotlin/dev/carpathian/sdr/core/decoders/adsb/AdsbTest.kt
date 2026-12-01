package dev.carpathian.sdr.core.decoders.adsb

import dev.carpathian.sdr.core.decoders.*
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.*
import org.junit.Test

class AdsbTest {
    private val path = File("src/test/resources/decoders/adsb")
    private val vectors
        get() = File(path, "published.hex").readLines()

    private fun clock(rate: Int = 2048000, segment: String = "0") =
        IqClock("fixture", segment, rate, 1090000000)

    private fun parse(hex: String, t: Long = 0, p: ModeSParser = ModeSParser()) =
        p.parse(ModeSFrame.fromHex(hex), t, 2048000)!!

    private fun decode(name: String, chunk: Int = 32768): List<AdsbEvent> {
        val rate = if ("2000000" in name) 2000000 else 2048000
        val b = File(path, name).readBytes()
        val e = AdsbIqEngine()
        val out = ArrayList<AdsbEvent>()
        var at = 0
        while (at < b.size / 2) {
            val n = minOf(chunk, b.size / 2 - at)
            out += e.process(b.copyOfRange(at * 2, (at + n) * 2), n, at.toLong(), clock(rate))
            at += n
        }
        out += e.finish()
        return out
    }

    @Test
    fun publishedCrcAndIdentity() {
        for (h in vectors) assertEquals(0, ModeSFrame.fromHex(h).syndrome)
        val r = parse(vectors[0])
        assertEquals("4840D6", r.icao)
        assertEquals("KLM1023", (r.report as AdsbReport.Identity).callsign)
    }

    @Test
    fun publishedAltitudeAndCpr() {
        val e = parse(vectors[1]).report as AdsbReport.Airborne
        val o = parse(vectors[2]).report as AdsbReport.Airborne
        assertEquals(Altitude(38000, AltitudeKind.BAROMETRIC_FEET), e.altitude)
        val pos = GlobalCpr.position(e.cpr, o.cpr, false)!!
        assertEquals(52.2572021484375, pos.first, 1e-8)
        assertEquals(3.91937255859375, pos.second, 1e-8)
        val odd = GlobalCpr.position(e.cpr, o.cpr, true)!!
        assertEquals(52.26578017412606, odd.first, 1e-8)
        assertEquals(3.938912527901786, odd.second, 1e-8)
    }

    @Test
    fun publishedGroundVelocity() {
        val r = parse(vectors[3]).report as AdsbReport.Velocity
        assertEquals(159.20113064925135, r.groundSpeedKnots!!, 1e-8)
        assertEquals(182.8803775528476, r.trackDegrees!!, 1e-8)
        assertEquals(-832, r.verticalFeetPerMinute)
        assertEquals(550, r.gnssMinusBaroFeet)
        assertNull(r.headingDegrees)
        assertNull(r.airspeedKnots)
        assertFalse(r.verticalBarometric)
    }

    @Test
    fun publishedAirVelocity() {
        val r = parse(vectors[4]).report as AdsbReport.Velocity
        assertEquals(243.984375, r.headingDegrees!!, 1e-8)
        assertEquals(375, r.airspeedKnots)
        assertTrue(r.trueAirspeed!!)
        assertEquals(-2304, r.verticalFeetPerMinute)
        assertNull(r.groundSpeedKnots)
        assertNull(r.trackDegrees)
        assertNull(r.gnssMinusBaroFeet)
    }

    @Test
    fun badCrcEveryBit() {
        for (h in vectors) for (i in 0 until 112) {
            val b = ModeSFrame.fromHex(h).copyBytes()
            b[i / 8] = (b[i / 8].toInt() xor (128 ushr (i % 8))).toByte()
            if (i == 0) continue // changing format length is rejected by the frame constructor
            assertNull(ModeSParser().parse(ModeSFrame.fromBytes(b), 0, 2048000))
        }
    }

    @Test
    fun strictWireValidationAndOwnership() {
        assertFailsWith<IllegalArgumentException> { ModeSFrame.fromHex("00") }
        assertFailsWith<IllegalArgumentException> { ModeSFrame.fromHex("Z".repeat(28)) }
        val b = ModeSFrame.fromHex(vectors[0]).copyBytes()
        val f = ModeSFrame.fromBytes(b)
        b.fill(0)
        assertEquals(vectors[0], f.hex)
        f.copyBytes().fill(0)
        assertEquals(vectors[0], f.hex)
    }

    private fun modified(hex: String, edit: (ByteArray) -> Unit): ModeSFrame {
        val b = ModeSFrame.fromHex(hex).copyBytes()
        edit(b)
        b[b.size - 3] = 0
        b[b.size - 2] = 0
        b[b.size - 1] = 0
        val s = ModeSFrame.crc(b)
        for (i in 0..2) b[b.size - 3 + i] = (s ushr (16 - 8 * i)).toByte()
        return ModeSFrame.fromBytes(b)
    }

    @Test
    fun df18NotMisidentifiedAsIcao() {
        val f = modified(vectors[0]) { it[0] = 0x90.toByte() }
        assertEquals(0, f.syndrome)
        assertNull(ModeSParser().parse(f, 0, 2048000))
    }

    @Test
    fun parityRequiresTrustedAddressAndExpires() {
        val p = ModeSParser()
        val base = modified("20000000000000") {}
        val b = base.copyBytes()
        val addr = 0x4840d6
        for (i in 0..2) b[4 + i] = (b[4 + i].toInt() xor (addr ushr (16 - 8 * i))).toByte()
        val f = ModeSFrame.fromBytes(b)
        assertEquals(addr, f.syndrome)
        assertNull(p.parse(f, 0, 2048000))
        p.parse(ModeSFrame.fromHex(vectors[0]), 1, 2048000)
        assertEquals("4840D6", p.parse(f, 2, 2048000)!!.icao)
        assertNull(p.parse(f, 31L * 2048000, 2048000))
        p.reset()
        assertNull(p.parse(f, 0, 2048000))
    }

    @Test
    fun shortAllCallIiZero() {
        val f = modified("584840D6000000") {}
        assertEquals(0, f.syndrome)
        assertEquals("PI-II0", ModeSParser().parse(f, 0, 2048000)!!.parity)
        val b = f.copyBytes()
        b[6] = (b[6].toInt() xor 1).toByte()
        assertNull(ModeSParser().parse(ModeSFrame.fromBytes(b), 0, 2048000))
    }

    @Test
    fun allDeclaredRatesAndImpairedFullChain() {
        for (name in
            listOf(
                "clean-2000000.cu8",
                "clean-2048000.cu8",
                "impaired-2048000.cu8",
                "stress-2048000.cu8",
            )) {
            val frames = decode(name).filterIsInstance<AdsbEvent.Frame>()
            assertEquals(vectors, frames.map { it.decoded.frame.hex }, name)
            val table = AdsbAircraftTable()
            frames.forEach { table.accept(it) }
            assertEquals(4, table.snapshot().size)
            assertNotNull(table.snapshot().single { it.icao == "40621D" }.position)
            assertTrue(frames.all { it.source.sampleZeroUtcMillis == null })
        }
    }

    @Test
    fun chunkInvariance() {
        val ordinary = decode("impaired-2048000.cu8").filterIsInstance<AdsbEvent.Frame>()
        for (n in listOf(1, 7, 127, 2047)) {
            val alternate = decode("impaired-2048000.cu8", n).filterIsInstance<AdsbEvent.Frame>()
            assertEquals(
                ordinary.map { it.decoded.frame.hex to it.observedSample },
                alternate.map { it.decoded.frame.hex to it.observedSample },
            )
        }
    }

    @Test
    fun invalidBlockIsAtomic() {
        val e = AdsbIqEngine()
        val b = File(path, "clean-2048000.cu8").readBytes()
        val c = clock()
        assertFailsWith<IllegalArgumentException> { e.process(b, 0, 0, c) }
        assertFailsWith<IllegalArgumentException> { e.process(b, 32769, 0, c) }
        assertFailsWith<IllegalArgumentException> { e.process(b, 1, -1, c) }
        assertFailsWith<ArithmeticException> { e.process(b, 1, Long.MAX_VALUE, c) }
        assertFailsWith<IllegalArgumentException> { e.process(b, 1, 0, clock(1024000)) }
        assertFailsWith<IllegalArgumentException> {
            e.process(b, 1, 0, c.copy(hardwareCenterHz = 1089000000))
        }
        assertFailsWith<ArithmeticException> {
            e.process(b, 1, 2048000, c.copy(sampleZeroUtcMillis = Long.MAX_VALUE))
        }
        val out = e.process(b, b.size / 2, 0, c) + e.finish()
        assertEquals(vectors, out.filterIsInstance<AdsbEvent.Frame>().map { it.decoded.frame.hex })
    }

    @Test
    fun noiseAndSwappedIq() {
        val random = java.util.Random(1090)
        val noise = ByteArray(65536)
        random.nextBytes(noise)
        val e = AdsbIqEngine()
        assertTrue(
            e.process(noise, 32768, 0, clock()).filterIsInstance<AdsbEvent.Frame>().isEmpty()
        )
        val b = File(path, "clean-2048000.cu8").readBytes()
        for (i in b.indices step 2) {
            val t = b[i]
            b[i] = b[i + 1]
            b[i + 1] = t
        }
        val receiver = AdsbIqEngine()
        assertEquals(
            vectors,
            (receiver.process(b, b.size / 2, 0, clock()) + receiver.finish())
                .filterIsInstance<AdsbEvent.Frame>()
                .map { it.decoded.frame.hex },
        )
    }

    @Test
    fun truncatedEofAndSourceGapNeverJoin() {
        val b = File(path, "clean-2048000.cu8").readBytes()
        val split = 2200
        val e = AdsbIqEngine()
        val a = e.process(b.copyOfRange(0, split * 2), split, 0, clock())
        assertTrue((a + e.finish()).filterIsInstance<AdsbEvent.Frame>().isEmpty())
        val x = AdsbIqEngine()
        x.process(b.copyOfRange(0, split * 2), split, 0, clock())
        val out =
            x.process(
                b.copyOfRange(split * 2, b.size),
                b.size / 2 - split,
                split.toLong(),
                clock(segment = "1"),
            ) + x.finish()
        assertEquals(
            vectors.drop(1),
            out.filterIsInstance<AdsbEvent.Frame>().map { it.decoded.frame.hex },
        )
    }

    private fun event(index: Int, t: Long, c: IqClock = clock()) =
        AdsbEvent.Frame(c, t, t, parse(vectors[index], t))

    @Test
    fun fieldAgeIsIndependent() {
        val t = AdsbAircraftTable()
        t.accept(event(1, 0))
        val a = t.accept(event(2, 2048000))!!
        assertEquals(2048000L, a.position!!.sample)
        // same address with different payload: synthetic fixture supplemental
        val f =
            modified(vectors[0]) {
                it[1] = 0x40
                it[2] = 0x62
                it[3] = 0x1d
            }
        val identity = ModeSParser().parse(f, 3L * 2048000, 2048000)!!
        val later = t.accept(AdsbEvent.Frame(clock(), 3L * 2048000, 3L * 2048000, identity))!!
        assertEquals(a.position, later.position)
        assertEquals("KLM1023", later.callsign!!.value)
        assertEquals(3L * 2048000, later.lastHeard.sample)
    }

    @Test
    fun staleCprAndGapsAndOutOfOrder() {
        val t = AdsbAircraftTable()
        t.accept(event(1, 0))
        assertNull(t.accept(event(2, 11L * 2048000))!!.position)
        t.clear()
        t.accept(event(1, 0))
        t.gap()
        assertNull(t.accept(event(2, 2048000))!!.position)
        assertNull(t.accept(event(1, 0)))
        t.clear()
        t.accept(event(1, 0))
        val p = t.accept(event(2, 2048000))!!.position
        t.gap()
        assertEquals(p, t.snapshot().single().position)
        assertTrue(t.snapshot().single().trail.isEmpty())
    }

    @Test
    fun cacheBounds() {
        val t = AdsbAircraftTable(2, 1)
        for (i in 0..4) t.accept(event(i, i.toLong()))
        assertEquals(2, t.snapshot().size)
        val a = AdsbAircraftTable(2, 1)
        a.accept(event(1, 0))
        a.accept(event(2, 1))
        a.accept(event(1, 2))
        assertEquals(1, a.snapshot().single().trail.size)
    }

    @Test
    fun unknownAltitudeAndVelocityRemainUnknown() {
        val f =
            modified(vectors[1]) {
                it[5] = 0
                it[6] = (it[6].toInt() and 15).toByte()
            }
        assertNull((ModeSParser().parse(f, 0, 2048000)!!.report as AdsbReport.Airborne).altitude)
        val v = modified(vectors[3]) { for (i in 5..10) it[i] = 0 }
        val r = ModeSParser().parse(v, 0, 2048000)!!.report as AdsbReport.Velocity
        assertNull(r.groundSpeedKnots)
        assertNull(r.trackDegrees)
        assertNull(r.verticalFeetPerMinute)
    }

    @Test
    fun workerResetRejectsInFlightOldPublication() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val w =
            AdsbIqWorker(2) {
                entered.countDown()
                release.await(2, TimeUnit.SECONDS)
            }
        try {
            val b = File(path, "clean-2048000.cu8").readBytes()
            assertTrue(w.offer(b, b.size / 2, 0, clock()))
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            w.reset("Retuned")
            release.countDown()
            w.finish()
            assertTrue(w.awaitClosed(3000))
            assertNull(w.failure)
            assertTrue(w.drain().none { it is AdsbEvent.Frame })
        } finally {
            release.countDown()
            w.close()
        }
    }

    @Test
    fun workerOverflowOwnedCopyAndCancellation() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val w =
            AdsbIqWorker(2) {
                entered.countDown()
                release.await(2, TimeUnit.SECONDS)
            }
        val b = File(path, "clean-2048000.cu8").readBytes()
        val n = b.size / 2
        try {
            w.offer(b, n, 0, clock())
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            for (i in 1..10) w.offer(b, n, i.toLong() * n, clock())
            assertTrue(w.droppedBlocks > 0)
            w.close()
            release.countDown()
            assertTrue(w.awaitClosed(3000))
            assertTrue(w.drain().none { it is AdsbEvent.Frame })
        } finally {
            release.countDown()
            w.close()
        }
    }

    @Test
    fun workerFiniteEofAndPluginAdapter() {
        val plugin = AdsbIqDecoder()
        assertEquals(4, plugin.apiVersion)
        assertTrue(plugin.accepts(2048000, 1090000000))
        val w = AdsbIqWorker()
        val b = File(path, "clean-2048000.cu8").readBytes()
        assertTrue(w.offer(b, b.size / 2, 0, clock()))
        b.fill(0)
        w.finish()
        assertTrue(w.awaitClosed(3000))
        assertNull(w.failure)
        val events = w.drain()
        assertEquals(5, events.filterIsInstance<AdsbEvent.Frame>().size)
        assertTrue(events.last() is AdsbEvent.End)
    }

    private fun rf(frame: ModeSFrame, prefix: Int = 32): ByteArray {
        val bits = frame.copyBytes()
        val n = bits.size * 8
        val out = ByteArray((prefix + 16 + n * 2) * 2) { 127 }
        fun high(t: Int) {
            out[2 * (prefix + t)] = 220.toByte()
        }
        for (t in listOf(0, 2, 7, 9)) high(t)
        for (i in 0 until n) high(
            16 + i * 2 + (if (bits[i / 8].toInt() and (128 ushr (i % 8)) != 0) 0 else 1)
        )
        return out
    }

    @Test
    fun shortAndLongFramesAtExactEof() {
        val short = modified("584840D6000000") {}
        for (f in listOf(short, ModeSFrame.fromHex(vectors[0]))) {
            val b = rf(f)
            val e = AdsbIqEngine()
            val c = clock(2000000)
            val out = e.process(b, b.size / 2, 0, c) + e.finish()
            val found = out.filterIsInstance<AdsbEvent.Frame>().single()
            assertEquals(f.hex, found.decoded.frame.hex)
            assertTrue(found.observedSample < b.size / 2)
            assertFailsWith<IllegalStateException> { e.process(b, b.size / 2, 0, c) }
        }
    }

    @Test
    fun malformedRfCrcRejectedAndReacquires() {
        val original = ModeSFrame.fromHex(vectors[0])
        val bytes = original.copyBytes()
        bytes[6] = (bytes[6].toInt() xor 1).toByte()
        val corrupt = rf(ModeSFrame.fromBytes(bytes))
        val good = rf(original)
        val b = corrupt + good
        val e = AdsbIqEngine()
        val out = e.process(b, b.size / 2, 0, clock(2000000)) + e.finish()
        assertEquals(
            listOf(original.hex),
            out.filterIsInstance<AdsbEvent.Frame>().map { it.decoded.frame.hex },
        )
    }

    @Test
    fun shortThenLongBackToBack() {
        val short = modified("584840D6000000") {}
        val long = ModeSFrame.fromHex(vectors[0])
        val b = rf(short) + rf(long, 0)
        val e = AdsbIqEngine()
        assertEquals(
            listOf(short.hex, long.hex),
            (e.process(b, b.size / 2, 0, clock(2000000)) + e.finish())
                .filterIsInstance<AdsbEvent.Frame>()
                .map { it.decoded.frame.hex },
        )
    }

    @Test
    fun explicitResetDiscardsPartialBurst() {
        val f = ModeSFrame.fromHex(vectors[0])
        val b = rf(f)
        val e = AdsbIqEngine()
        val c = clock(2000000)
        e.process(b.copyOfRange(0, 200), 100, 0, c)
        e.reset("Lost RF")
        val out = e.process(b.copyOfRange(200, b.size), b.size / 2 - 100, 100, c) + e.finish()
        assertTrue(out.filterIsInstance<AdsbEvent.Frame>().isEmpty())
    }

    @Test
    fun utcUsesSourceTicksAndPreservesUnknown() {
        val b = rf(ModeSFrame.fromHex(vectors[0]))
        val c = clock(2000000).copy(sampleZeroUtcMillis = 1700000000000)
        val e = AdsbIqEngine()
        val out = e.process(b, b.size / 2, 0, c) + e.finish()
        val f = out.filterIsInstance<AdsbEvent.Frame>().single()
        assertEquals(1700000000000, c.utcMillis(f.preambleSample))
        assertNull(clock().utcMillis(1234))
    }

    @Test
    fun geographicCprValidation() {
        val even = Cpr(false, 93000, 51372, false)
        val odd = Cpr(true, 74158, 50194, false)
        assertNull(GlobalCpr.position(even, odd.copy(geometric = true), false))
        assertNull(GlobalCpr.position(even.copy(latitude = -1), odd, false))
        assertFailsWith<IllegalArgumentException> { GlobalCpr.position(odd, even, false) }
    }

    @Test
    fun cprMustNotCrossAltitudeKindOrSource() {
        val t = AdsbAircraftTable()
        t.accept(event(1, 0))
        val o = event(2, 100)
        val r = o.decoded.report as AdsbReport.Airborne
        val geometric =
            o.copy(decoded = o.decoded.copy(report = r.copy(cpr = r.cpr.copy(geometric = true))))
        assertNull(t.accept(geometric)!!.position)
        t.clear()
        t.accept(event(1, 0))
        assertNull(t.accept(event(2, 100, clock(segment = "new")))!!.position)
    }

    @Test
    fun longPositionGapBreaksTrail() {
        val t = AdsbAircraftTable()
        t.accept(event(1, 0))
        t.accept(event(2, 1))
        t.accept(event(1, 70L * 2048000))
        val a = t.accept(event(2, 70L * 2048000 + 1))!!
        assertTrue(a.trail.size <= 2)
        assertTrue(a.trail.all { it.sample >= 70L * 2048000 })
    }

    @Test
    fun boundedTrustCacheAndMonotonicAcceptedFrames() {
        val p = ModeSParser(1)
        val first = p.parse(ModeSFrame.fromHex(vectors[0]), 100, 2048000)!!
        assertNull(p.parse(ModeSFrame.fromHex(vectors[0]), 99, 2048000))
        p.parse(ModeSFrame.fromHex(vectors[3]), 101, 2048000)
        val base = modified("20000000000000") {}
        val b = base.copyBytes()
        val addr = first.icao.toInt(16)
        for (i in 0..2) b[4 + i] = (b[4 + i].toInt() xor (addr ushr (16 - 8 * i))).toByte()
        assertNull(p.parse(ModeSFrame.fromBytes(b), 102, 2048000))
    }

    @Test
    fun unsupportedValidTypeRemainsRawWithoutPosition() {
        val f = modified(vectors[0]) { it[4] = 0xf8.toByte() }
        val d = ModeSParser().parse(f, 0, 2048000)!!
        assertTrue(d.report is AdsbReport.Unsupported)
        val t = AdsbAircraftTable()
        assertNull(t.accept(AdsbEvent.Frame(clock(), 0, 0, d))!!.position)
        assertEquals(f.hex, d.frame.hex)
    }

    @Test
    fun mailboxBoundAndEvictionIsVisible() {
        val processed = java.util.concurrent.Semaphore(0)
        val w = AdsbIqWorker(8) { processed.release() }
        val b = File(path, "clean-2048000.cu8").readBytes()
        val n = b.size / 2
        try {
            for (i in 0..59) {
                assertTrue(w.offer(b, n, i.toLong() * n, clock()))
                assertTrue(processed.tryAcquire(2, TimeUnit.SECONDS))
            }
            w.finish()
            assertTrue(w.awaitClosed(3000))
            assertNull(w.failure)
            val out = w.drain()
            assertTrue(out.size <= 256)
            assertTrue(w.evictedEvents > 0)
            assertEquals(0, w.droppedBlocks)
        } finally {
            w.close()
        }
    }

    @Test
    fun publishedSurveillanceAltitudeAndSquawk() {
        for ((hex, alt, code) in
            listOf(Triple("2000171806A983", 36000, null), Triple("2A00516D492B80", null, "0356"))) {
            val f = ModeSFrame.fromHex(hex)
            val address = f.syndrome
            // Explicit synthetic DF17 establishes the address required by AP validation.
            val seed =
                modified(vectors[0]) {
                    for (i in 0..2) it[1 + i] = (address ushr (16 - 8 * i)).toByte()
                }
            val p = ModeSParser()
            p.parse(seed, 0, 2048000)
            val r = p.parse(f, 1, 2048000)!!.report as AdsbReport.Surveillance
            assertEquals(alt, r.altitude?.value)
            assertEquals(code, r.squawk)
        }
    }
}
