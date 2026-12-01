package dev.carpathian.sdr.core.decoders.ais

import java.io.File
import kotlin.test.*

class AisProtocolTest {
    @Test
    fun independentFieldsCoverEverySupportedType() {
        val published =
            assertNotNull(
                AisMessage.fromWire(
                    AisTestData.bytes(
                        File(AisTestData.root, "published-reference.hex").readText().trim()
                    )
                )
            )
        val known = assertIs<AisReport.Dynamic>(AisParser.parse(published))
        assertEquals(477553000, known.mmsi)
        assertEquals(47.58283333333333, known.position!!.latitude, 1e-8)
        assertEquals(-122.34583333333333, known.position.longitude, 1e-8)
        assertEquals(181, known.headingDegrees)
        assertEquals(
            listOf("!AIVDM,1,1,,B,177KQJ5000G?tO`K>RA1wUbN0TKH,0*5C"),
            AisNmea.sentences(published, AisChannel.B, 0),
        )
        val events = AisTestData.events()
        for (e in events) {
            when (e.message.type) {
                1,
                2,
                3,
                18 -> {
                    val d = assertIs<AisReport.Dynamic>(e.report)
                    assertEquals(12.3, d.speedKnots)
                    assertEquals(87.6, d.courseDegrees)
                    assertEquals(88, d.headingDegrees)
                    assertEquals(42, d.utcSecondRaw)
                }
                5 -> {
                    val s = assertIs<AisReport.Static>(e.report)
                    assertEquals("ZARE TEST", s.name)
                    assertEquals("CTTEST", s.callsign)
                    assertEquals(9234567, s.imoOrFlagStateNumber)
                    assertEquals("PORTO", s.destination)
                    assertEquals(4.2, s.draughtMeters)
                    assertEquals(AisEta(11, 2, 14, 30), s.eta)
                    assertEquals(45, s.dimensions?.bowMeters)
                }
                24 -> {
                    val s = assertIs<AisReport.Static>(e.report)
                    if (s.part == 0) assertEquals("PORTO TEST", s.name)
                    else {
                        assertEquals("CTTEST", s.callsign)
                        assertEquals(36, s.shipType)
                    }
                }
                19 -> {
                    val x = assertIs<AisReport.Extended>(e.report)
                    assertEquals("EXTENDED TEST", x.identity.name)
                    assertEquals(37, x.identity.shipType)
                    assertEquals(41.15, x.dynamic.position?.latitude)
                }
                14 -> assertIs<AisReport.Unsupported>(e.report)
            }
        }
    }

    @Test
    fun unknownZeroAndSaturatedValuesAreDistinct() {
        val v = AisTestData.vectors()
        val u = assertIs<AisReport.Dynamic>(AisParser.parse(v.getValue("unknown")))
        assertNull(u.position)
        assertNull(u.speedKnots)
        assertNull(u.courseDegrees)
        assertNull(u.headingDegrees)
        assertNull(u.navigationStatus)
        assertNull(u.rateOfTurnRaw)
        assertNull(u.rateOfTurnDegPerMinute)
        assertEquals(60, u.utcSecondRaw)
        val zero = assertIs<AisReport.Dynamic>(AisParser.parse(v.getValue("zero")))
        assertEquals(AisPosition(0.0, 0.0), zero.position)
        assertEquals(0.0, zero.speedKnots)
        assertEquals(0, zero.headingDegrees)
        val sat = assertIs<AisReport.Dynamic>(AisParser.parse(v.getValue("saturated")))
        assertEquals(AisPosition(-90.0, -180.0), sat.position)
        assertEquals(102.2, sat.speedKnots)
        assertTrue(sat.speedAtLeast)
        assertEquals(359.9, sat.courseDegrees)
        assertEquals(63, sat.utcSecondRaw)
        val stat = assertIs<AisReport.Static>(AisParser.parse(v.getValue("static-unknown")))
        assertNull(stat.name)
        assertNull(stat.callsign)
        assertNull(stat.imoOrFlagStateNumber)
        assertNull(stat.draughtMeters)
        assertEquals(AisEta(null, null, null, null), stat.eta)
        assertTrue(
            assertIs<AisReport.Static>(AisParser.parse(v.getValue("static-saturated")))
                .draughtAtLeast
        )
    }

    @Test
    fun auxiliaryPartBUsesMothershipRatherThanDimensions() {
        val s =
            assertIs<AisReport.Static>(AisParser.parse(AisTestData.vectors().getValue("auxiliary")))
        assertEquals(981234567, s.mmsi)
        assertEquals(211234567, s.mothershipMmsi)
        assertNull(s.dimensions)
    }

    @Test
    fun fcsDamageAndImmutableWireCopies() {
        val m = AisTestData.events().first().message
        val good = m.copyWire()
        val copy = assertNotNull(AisMessage.fromWire(good))
        good.fill(0)
        assertContentEquals(m.copyPayload(), copy.copyPayload())
        assertNull(AisMessage.fromWire(good))
        val damaged = m.copyWire()
        damaged[12] = (damaged[12].toInt() xor 1).toByte()
        assertNull(AisMessage.fromWire(damaged))
        assertEquals(0x906e, AisMessage.crc("123456789".toByteArray()) xor 0xffff)
    }

    @Test
    fun nmeaExportMatchesIndependentPyaisArmoringFillAndChecksums() {
        val records = File(AisTestData.root, "expected-nmea.tsv").readLines()
        for (line in records) {
            val p = line.split('\t')
            val m = assertNotNull(AisMessage.fromWire(AisTestData.bytes(p[1])))
            assertEquals(p.drop(2), AisNmea.sentences(m, AisChannel.valueOf(p[0]), 0))
        }
    }

    private fun flag() = listOf(false, true, true, true, true, true, true, false)

    private fun stuff(bytes: ByteArray) = buildList {
        var run = 0
        for (b in bytes) repeat(8) {
            val bit = b.toInt() and (1 shl it) != 0
            add(bit)
            run = if (bit) run + 1 else 0
            if (run == 5) {
                add(false)
                run = 0
            }
        }
    }

    @Test
    fun hdlcStuffingAbortsTruncationOversizeAndConcatenation() {
        val message = AisTestData.events().first().message
        val bits = flag() + stuff(message.copyWire()) + flag()
        val out = ArrayList<AisMessage>()
        val h = AisHdlc(out::add)
        (bits + bits).forEach(h::bit)
        assertEquals(2, out.size)
        val broken = message.copyWire()
        broken[10] = (broken[10].toInt() xor 2).toByte()
        (flag() + stuff(broken) + flag()).forEach(h::bit)
        assertEquals(2, out.size)
        bits.take(bits.size / 2).forEach(h::bit)
        repeat(8) { h.bit(true) }
        bits.drop(bits.size / 2).forEach(h::bit)
        assertEquals(2, out.size)
        flag().forEach(h::bit)
        repeat(10000) { h.bit(false) }
        flag().forEach(h::bit)
        assertEquals(2, out.size)
        bits.forEach(h::bit)
        assertEquals(3, out.size)
    }

    private fun crc(payload: ByteArray): ByteArray {
        val c = AisMessage.crc(payload) xor 0xffff
        return payload + byteArrayOf(c.toByte(), (c ushr 8).toByte())
    }

    @Test
    fun unsupportedTypeAndBadKnownLengthsStayRawWithoutPosition() {
        val m = AisTestData.events().first().message
        val bytes = m.copyPayload() + byteArrayOf(0)
        val long = assertNotNull(AisMessage.fromWire(crc(bytes)))
        assertIs<AisReport.Unsupported>(AisParser.parse(long))
        val future = m.copyPayload()
        future[0] = (63 shl 2).toByte()
        val reserved = assertNotNull(AisMessage.fromWire(crc(future)))
        assertIs<AisReport.Unsupported>(AisParser.parse(reserved))
        assertFailsWith<IllegalArgumentException> { m.unsigned(-1, 8) }
    }
}
