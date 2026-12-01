package dev.carpathian.sdr.core.decoders.rds

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RdsEngineTest {
    // Fixture encoder is deliberately restricted to the RDS polynomial/offset construction;
    // decoded expected station values are asserted independently, not derived from the decoder.
    private fun block(word: Int, offset: Int): List<Byte> {
        val bits = word shl 10
        val check = RdsCheck.remainder(bits) xor offset
        val encoded = bits or check
        return (25 downTo 0).map { ((encoded ushr it) and 1).toByte() }
    }

    private fun group(pi: Int, b: Int, c: Int, d: Int): ByteArray =
        (block(pi, 0x0fc) +
                block(b, 0x198) +
                block(c, if (b and 0x0800 == 0) 0x168 else 0x350) +
                block(d, 0x1B4))
            .toByteArray()

    private fun ps(pi: Int, segment: Int, text: String): ByteArray =
        group(
            pi,
            0x0400 or (10 shl 5) or segment,
            0,
            (text[segment * 2].code shl 8) or text[segment * 2 + 1].code,
        )

    @Test
    fun completePsAndRdsFlags() {
        val events = mutableListOf<RdsEvent>()
        val e = RdsBitstreamEngine(events::add)
        e.start(MpxOrigin("live", "seg1", 9000, 171000))
        for (i in 0..3) e.bits(ps(0xD3C2, i, "TEST FM "))
        val station = events.filterIsInstance<RdsEvent.Station>().last().value
        assertEquals(0xD3C2, station.pi)
        assertEquals("TEST FM", station.ps)
        assertTrue(station.psComplete)
        assertEquals(10, station.pty)
        assertEquals(true, station.tp)
        assertEquals(false, station.ta)
        assertFalse(station.stale)
    }

    @Test
    fun corruptedCheckwordMustNotPublish() {
        val events = mutableListOf<RdsEvent>()
        val e = RdsBitstreamEngine(events::add)
        e.start(MpxOrigin("x", "y", 0, 171000))
        val bad = ps(0xABCD, 0, "TEST FM ")
        bad[40] = (bad[40].toInt() xor 1).toByte()
        e.bits(bad)
        assertTrue(events.none { it is RdsEvent.Station })
    }

    @Test
    fun chunksAndGaps() {
        val events = mutableListOf<RdsEvent>()
        val e = RdsBitstreamEngine(events::add)
        e.start(MpxOrigin("src", "one", 1_000_000, 171000))
        val stream = (0..3).flatMap { ps(0x1234, it, "RADIOABC").toList() }.toByteArray()
        stream.forEach { e.bits(byteArrayOf(it)) }
        assertTrue(events.filterIsInstance<RdsEvent.Station>().last().value.psComplete)
        e.gap("retune")
        assertTrue(events.filterIsInstance<RdsEvent.Station>().last().value.stale)
        e.start(MpxOrigin("src", "two", 2_000_000, 171000))
        e.bits(ps(0x5678, 0, "NEWRADIO"))
        val v = events.filterIsInstance<RdsEvent.Station>().last().value
        assertEquals(0x5678, v.pi)
        assertFalse(v.psComplete)
        assertEquals("NE", v.ps?.trimEnd())
    }

    @Test
    fun radiotextTwoAAndAbChange() {
        val events = mutableListOf<RdsEvent>()
        val e = RdsBitstreamEngine(events::add)
        e.start(MpxOrigin("source", "1", 0, 171000))
        fun rt(ab: Int, seg: Int, value: String): ByteArray =
            group(
                0x1111,
                0x2000 or (ab shl 4) or seg,
                (value[0].code shl 8) or value[1].code,
                (value[2].code shl 8) or value[3].code,
            )
        e.bits(rt(0, 0, "HELL"))
        e.bits(rt(0, 1, "O!\r "))
        assertEquals("HELLO!", events.filterIsInstance<RdsEvent.Station>().last().value.radioText)
        assertTrue(events.filterIsInstance<RdsEvent.Station>().last().value.radioTextComplete)
        e.bits(rt(1, 0, "NEXT"))
        assertFalse(events.filterIsInstance<RdsEvent.Station>().last().value.radioTextComplete)
        assertEquals("NEXT", events.filterIsInstance<RdsEvent.Station>().last().value.radioText)
    }

    @Test
    fun rejectUnsupportedRate() {
        var failed = false
        try {
            MpxOrigin("x", "y", 0, 64000)
        } catch (_: IllegalArgumentException) {
            failed = true
        }
        assertTrue(failed)
    }

    @Test
    fun twoBUsesCPrimeAndTwoByteText() {
        val events = mutableListOf<RdsEvent>()
        val e = RdsBitstreamEngine(events::add)
        e.start(MpxOrigin("one", "segment", 0, 171000))
        val b = 0x2800 or (7 shl 5)
        e.bits(group(0x3333, b, 0x3333, ('O'.code shl 8) or 'K'.code))
        val station = events.filterIsInstance<RdsEvent.Station>().last().value
        assertEquals(0x3333, station.pi)
        assertEquals("OK", station.radioText)
        assertEquals('B', station.groupVersion)
        assertEquals(7, station.pty)
    }

    @Test
    fun mismatchedOffsetIsRejected() {
        val events = mutableListOf<RdsEvent>()
        val e = RdsBitstreamEngine(events::add)
        e.start(MpxOrigin("one", "segment", 0, 171000))
        val wrongC =
            (block(0x2345, 0x0fc) +
                    block(0x2800, 0x198) +
                    block(0x0000, 0x168) +
                    block(0x0000, 0x1B4))
                .toByteArray()
        e.bits(wrongC)
        assertTrue(events.none { it is RdsEvent.Station })
    }

    @Test
    fun wrongSourceMetadataAndClose() {
        val e = RdsBitstreamEngine {}
        var badId = false
        try {
            MpxOrigin("", "s", 0, 171000)
        } catch (_: IllegalArgumentException) {
            badId = true
        }
        assertTrue(badId)
        e.start(MpxOrigin("source", "s", 0, 171000))
        e.close()
        var rejected = false
        try {
            e.bits(byteArrayOf(0))
        } catch (_: IllegalStateException) {
            rejected = true
        }
        assertTrue(rejected)
    }

    @Test
    fun changedPsSegmentDoesNotExposePreviousFragments() {
        val events = mutableListOf<RdsEvent>()
        val e = RdsBitstreamEngine(events::add)
        e.start(MpxOrigin("x", "1", 0, 171000))
        for (i in 0..3) e.bits(ps(0x1234, i, "OLD TEXT"))
        e.bits(ps(0x1234, 0, "NEW NAME"))
        val v = events.filterIsInstance<RdsEvent.Station>().last().value
        assertEquals("NE", v.ps)
        assertFalse(v.psComplete)
    }

    @Test
    fun changedRtSegmentDoesNotExposePreviousMessageTail() {
        val events = mutableListOf<RdsEvent>()
        val e = RdsBitstreamEngine(events::add)
        e.start(MpxOrigin("x", "1", 0, 171000))
        e.bits(group(0x1234, 0x2000, 0x4f4c, 0x4420)) // OLD
        e.bits(group(0x1234, 0x2001, 0x5445, 0x5854)) // TEXT
        e.bits(group(0x1234, 0x2000, 0x4e45, 0x5720)) // NEW
        val v = events.filterIsInstance<RdsEvent.Station>().last().value
        assertEquals("NEW", v.radioText)
        assertFalse(v.radioTextComplete)
    }

    @Test
    fun malformedBitBlockIsRejectedWithoutConsumingItsPrefix() {
        val events = mutableListOf<RdsEvent>()
        val e = RdsBitstreamEngine(events::add)
        e.start(MpxOrigin("x", "1", 0, 171000))
        var rejected = false
        try {
            e.bits(ps(0x1234, 0, "RADIO FM") + byteArrayOf(2))
        } catch (_: IllegalArgumentException) {
            rejected = true
        }
        assertTrue(rejected)
        assertTrue(events.none { it is RdsEvent.Station })
        e.status("check")
        assertEquals(0, events.filterIsInstance<RdsEvent.Status>().last().provenance.bitIndex)
        for (i in 0..3) e.bits(ps(0x1234, i, "RADIO FM"))
        assertTrue(events.filterIsInstance<RdsEvent.Station>().last().value.psComplete)
    }

    @Test
    fun eofIsIdempotentUnlockedAndRequiresNewStart() {
        val events = mutableListOf<RdsEvent>()
        val e = RdsBitstreamEngine(events::add)
        e.start(MpxOrigin("x", "1", 9000, 171000))
        e.bits(ps(0x1234, 0, "RADIO FM"))
        e.endOfInput()
        val count = events.size
        e.endOfInput()
        assertEquals(count, events.size)
        assertFalse(events.filterIsInstance<RdsEvent.Status>().last().locked)
        assertTrue(events.filterIsInstance<RdsEvent.Station>().last().value.stale)
        var rejected = false
        try {
            e.bits(byteArrayOf(0))
        } catch (_: IllegalStateException) {
            rejected = true
        }
        assertTrue(rejected)
        e.start(MpxOrigin("x", "2", 10000, 171000))
        e.bits(ps(0x5678, 0, "NEW TEXT"))
        assertEquals("NE", events.filterIsInstance<RdsEvent.Station>().last().value.ps)
    }

    @Test
    fun bVersionMustRepeatPiInCPrime() {
        val events = mutableListOf<RdsEvent>()
        val e = RdsBitstreamEngine(events::add)
        e.start(MpxOrigin("source", "segment", 0, 171000))
        e.bits(group(0x3333, 0x2800, 0x1234, 0x4f4b))
        assertTrue(events.none { it is RdsEvent.Station })
        assertFalse(events.filterIsInstance<RdsEvent.Status>().last().locked)
        e.bits(group(0x3333, 0x2800, 0x3333, 0x4f4b))
        assertEquals("OK", events.filterIsInstance<RdsEvent.Station>().last().value.radioText)
    }

    @Test
    fun invalidGroupAfterLockPublishesLossAndStaleStation() {
        val events = mutableListOf<RdsEvent>()
        val e = RdsBitstreamEngine(events::add)
        e.start(MpxOrigin("source", "segment", 1234, 171000))
        e.bits(ps(0x3333, 0, "RADIO FM"))
        assertTrue(events.filterIsInstance<RdsEvent.Status>().last().locked)
        e.bits(group(0x3333, 0x2800, 0x1234, 0x4f4b))
        assertFalse(events.filterIsInstance<RdsEvent.Status>().last().locked)
        assertTrue(events.filterIsInstance<RdsEvent.Station>().last().value.stale)
        e.bits(ps(0x5555, 0, "NEW NAME"))
        val v = events.filterIsInstance<RdsEvent.Station>().last().value
        assertFalse(v.stale)
        assertEquals(0x5555, v.pi)
        assertEquals("NE", v.ps)
    }

    @Test
    fun groupCountContinuesUpdatingAfterLock() {
        val events = mutableListOf<RdsEvent>()
        val e = RdsBitstreamEngine(events::add)
        e.start(MpxOrigin("live", "counter", 0, 171000))
        repeat(23) { i -> e.bits(ps(0xD3C2, i % 4, "TEST FM ")) }
        val statuses = events.filterIsInstance<RdsEvent.Status>()
        assertTrue(
            statuses.any { it.locked && it.validGroups >= 20 },
            "Group count in diagnostic status must not freeze at initial lock",
        )
        assertEquals(20L, statuses.maxOf { it.validGroups }) // periodic every ten groups
    }
}
