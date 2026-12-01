package dev.carpathian.sdr.core.decoders.voice

import dev.carpathian.sdr.core.decoders.*
import kotlin.test.*
import org.junit.Test

class DmrLocationTest {
    private fun sentence(body: String): String {
        var sum = 0
        body.forEach { sum = sum xor it.code }
        return "$$body*${"%02X".format(sum)}\r\n"
    }

    private val body = "GPRMC,120000.125,A,4100.000,N,00800.000,W,1.0,90.0,010126,,,A"

    private fun event(
        revision: Long = 1,
        sample: Long = 100,
        third: Int = 2,
        source: String = "live",
        location: VoiceLocation = checkNotNull(DmrNmeaRmc.parse(sentence(body))),
    ) =
        VoiceDataEvent(
            VoiceDataKind.LOCATION_REPORT,
            VoiceSource(IqClock(source, source, 1024000, 446193750, 1000), 446193750),
            revision,
            1,
            1,
            VoiceDataPosition(0),
            VoiceDataPosition(sample, third),
            6349,
            456,
            null,
            1,
            VoiceInputKind.entries[1],
            false,
            2,
            3,
            VoiceDataFormat.NMEA_RMC,
            VoicePrivacy.CLEAR,
            VoiceDataReason.NONE,
            19,
            location = location,
        )

    @Test
    fun hemispheresAndZero() {
        for (ns in listOf("N", "S")) for (ew in listOf("E", "W")) {
            val p =
                assertNotNull(
                    DmrNmeaRmc.parse(sentence(body.replace(",N,", ",$ns,").replace(",W,", ",$ew,")))
                )
            assertEquals(if (ns == "N") 41.0 else -41.0, p.latitude)
            assertEquals(if (ew == "E") 8.0 else -8.0, p.longitude)
            assertEquals(1852.0 / 3600, p.speedMetresPerSecond)
        }
        val p =
            assertNotNull(
                DmrNmeaRmc.parse(
                    sentence(body.replace("4100.000", "0000.000").replace("00800.000", "00000.000"))
                )
            )
        assertEquals(0.0, p.latitude)
        assertTrue(p.longitude == 0.0)
        assertNull(p.altitudeMetres)
        assertNull(p.accuracyMetres)
        assertNull(p.reportedUtcMillis)
        assertEquals(125000000, p.reportedTime!!.nanos)
    }

    @Test
    fun unavailableAndInvalidFix() {
        val p = assertNotNull(DmrNmeaRmc.parse(sentence("GPRMC,,A,0000,N,00000,E,,,,,,A")))
        assertNull(p.speedMetresPerSecond)
        assertNull(p.courseDegrees)
        assertNull(p.reportedTime)
        for (b in listOf(body.replace(",A,", ",V,"), body.dropLast(1) + "N")) {
            val invalid = assertNotNull(DmrNmeaRmc.parse(sentence(b)))
            assertEquals(VoiceFixValidity.INVALID, invalid.fixValidity)
            assertNull(invalid.latitude)
            val table = DmrTargetTable()
            assertFalse(table.accept(DmrPacketReport(event(location = invalid), "session")))
            assertTrue(table.snapshot().isEmpty())
        }
    }

    @Test
    fun rejectsMalformedAndIntegrityFailures() {
        val good = sentence(body)
        for (i in good.indices) assertNull(DmrNmeaRmc.parse(good.take(i)))
        for (b in
            listOf(
                body.replace("4100.000", "4160.000"),
                body.replace("4100.000", "9100.000"),
                body.replace("00800.000", "18000.001"),
                body.replace(",N,", ",,"),
                body.replace("90.0", "360.0"),
                body.replace("1.0", "NaN"),
                body.replace("010126", "310226"),
                body.replace("120000.125", "250000"),
                body.dropLast(1) + "S",
                body + ",V",
            )) assertNull(DmrNmeaRmc.parse(sentence(b)))
        assertNull(DmrNmeaRmc.parse(good.replace("4100", "4200")))
        assertNull(DmrNmeaRmc.parse("Lat:\n41°8'57.8\nLong:\n8°39'29.6\"\nSpeed:\n0KM/H"))
    }

    @Test
    fun boundedMapIdentityStaleAndExactClocks() {
        val table = DmrTargetTable(2, 2)
        val e = event()
        assertTrue(table.accept(DmrPacketReport(e, "owner")))
        assertFalse(table.accept(DmrPacketReport(e, "owner")))
        assertFalse(
            table.accept(
                DmrPacketReport(e.copy(duplicate = true, last = VoiceDataPosition(200)), "owner")
            )
        )
        assertFalse(table.accept(DmrPacketReport(event(sample = 99), "owner")))
        assertTrue(table.accept(DmrPacketReport(event(third = 0, sample = 101), "owner")))
        assertTrue(table.accept(DmrPacketReport(event(sample = 102), "owner")))
        assertEquals(2, table.snapshot().single().trail.size)
        assertEquals("DMR 6349", table.snapshot().single().name)
        assertTrue(table.accept(DmrPacketReport(event(revision = 2, sample = 103), "owner")))
        assertFalse(table.accept(DmrPacketReport(event(sample = 200), "owner")))
        assertEquals(1, table.snapshot().last().trail.size)
        assertTrue(table.accept(DmrPacketReport(event(source = "replay"), "replay-owner")))
        assertEquals(2, table.snapshot().size)
        table.gap()
        assertTrue(table.snapshot().all { it.trail.isEmpty() })
        val reducer = ReceivedTargetReducer()
        reducer.accept(DmrPacketReport(e, "owner"))
        val target = reducer.snapshot().single()
        assertEquals("dmr", target.protocol)
        assertEquals(ReceivedKind.STATION, target.kind)
        assertEquals(100L, target.position!!.sample)
        assertEquals(2, (target.lastReport as DmrPacketReport).event.last.third)
        reducer.clear("dmr")
        assertTrue(reducer.snapshot().isEmpty())
    }

    @Test
    fun rawNmeaParsingRemainsStrictUnlessExplicitlyRequested() {
        assertFalse(VoiceOptions().allowInvalidNmeaChecksum)
        val bad = sentence(body).replace("*", "*").let { it.dropLast(4) + "FF\r\n" }
        assertNull(DmrNmeaRmc.parse(bad))
        val accepted = assertNotNull(DmrNmeaRmc.parse(bad, true))
        assertFalse(accepted.nmeaChecksumValid)
        assertEquals(41.0, accepted.latitude)
        assertTrue(assertNotNull(DmrNmeaRmc.parse(sentence(body), true)).nmeaChecksumValid)
        val invalid = assertNotNull(DmrNmeaRmc.parse(bad.replace(",A,", ",V,"), true))
        assertFalse(invalid.nmeaChecksumValid)
        assertNull(invalid.latitude)
        for (s in
            listOf(
                bad.dropLast(1),
                bad.replace("41", "99"),
                bad.replace(",N,", ",,"),
                bad.replace("90.0", "360.0"),
                bad.replace("010126", "310226"),
                bad.replace("FF", "ZZ"),
            )) assertNull(DmrNmeaRmc.parse(s, true))
        assertFailsWith<IllegalArgumentException> { event(location = accepted) }
        val e = event().copy(validation = 3, location = accepted)
        assertTrue(DmrTargetTable().accept(DmrPacketReport(e, "override")))
    }

    @Test
    fun packetVerifiedChecksumMismatchIsAutomaticAndRetainsWarning() {
        val good = sentence(body)
        val bad = good.dropLast(4) + "FF\r\n"
        assertNull(DmrNmeaRmc.parse(bad))
        val accepted = assertNotNull(DmrNmeaRmc.parsePacket(bad, 3))
        assertFalse(accepted.nmeaChecksumValid)
        assertEquals(41.0, accepted.latitude)
        assertEquals(-8.0, accepted.longitude)
        val e = event().copy(validation = 3, location = accepted)
        assertTrue(DmrTargetTable().accept(DmrPacketReport(e, "crc-verified")))
        assertTrue(assertNotNull(DmrNmeaRmc.parsePacket(good, 19)).nmeaChecksumValid)
        // Never turn absent packet integrity or contradictory NMEA status into a position.
        for (flags in 0..31) if (flags != 3) assertNull(DmrNmeaRmc.parsePacket(bad, flags))
        assertNull(DmrNmeaRmc.parsePacket(good, 3))
        for (malformed in
            listOf(
                bad.dropLast(1),
                bad.replace("4100", "9100"),
                bad.replace(",N,", ",,"),
                bad.replace("FF", "ZZ"),
                bad.replace("90.0", "360.0"),
            )) assertNull(DmrNmeaRmc.parsePacket(malformed, 3))
        val void = assertNotNull(DmrNmeaRmc.parsePacket(bad.replace(",A,", ",V,"), 3))
        assertNull(void.latitude)
        assertFalse(DmrTargetTable().accept(DmrPacketReport(e.copy(location = void), "void")))
    }
}
