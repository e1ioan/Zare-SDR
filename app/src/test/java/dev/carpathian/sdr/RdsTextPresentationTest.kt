package dev.carpathian.sdr

import dev.carpathian.sdr.core.decoders.rds.*
import org.junit.Assert.*
import org.junit.Test

class RdsTextPresentationTest {
    private val provenance = RdsProvenance("live", "segment", 0, 171000, 0)

    private fun station(
        ps: String? = null,
        psComplete: Boolean = false,
        rt: String? = null,
        rtComplete: Boolean = false,
        pi: Int = 0x1234,
        ab: Int = 0,
        stale: Boolean = false,
    ) = RdsStation(pi, ps, psComplete, rt, rtComplete, 10, true, false, ab, 2, 'A', stale)

    private fun accept(state: RdsState, s: RdsStation) =
        reduceRds(state, RdsMpxWorker.RdsWorkerResult.Decoded(1, RdsEvent.Station(s, provenance)))

    private fun complete() =
        accept(
            RdsState(enabled = true, locked = true),
            station("TEST FM", true, "OLD MESSAGE", true),
        )

    @Test
    fun partialFirstMessageNeverReachesDisplay() {
        val s = accept(RdsState(), station("TE", rt = "OLD"))
        assertNull(s.station?.ps)
        assertNull(s.station?.radioText)
        assertFalse(s.station!!.psComplete)
        assertFalse(s.station!!.radioTextComplete)
    }

    @Test
    fun stationNameAndRadioTextPublishIndependentlyWhenComplete() {
        val ps = accept(RdsState(), station("TEST FM", true, "HELL"))
        assertEquals("TEST FM", ps.station?.ps)
        assertNull(ps.station?.radioText)
        val rt = accept(ps, station("TE", rt = "HELLO", rtComplete = true))
        assertEquals("TEST FM", rt.station?.ps)
        assertEquals("HELLO", rt.station?.radioText)
    }

    @Test
    fun abChangeAndPartialReplacementKeepBothCompleteFields() {
        val old = complete()
        val next = accept(old, station("NE", rt = "NEXT", ab = 1))
        assertEquals("TEST FM", next.station?.ps)
        assertEquals("OLD MESSAGE", next.station?.radioText)
        assertTrue(next.station!!.psComplete)
        assertTrue(next.station!!.radioTextComplete)
        val full = accept(next, station("NEW NAME", true, "NEXT MESSAGE", true, ab = 1))
        assertEquals("NEW NAME", full.station?.ps)
        assertEquals("NEXT MESSAGE", full.station?.radioText)
    }

    @Test
    fun identicalCompleteBroadcastDoesNotPublishNewStateOrText() {
        val old = complete()
        val repeated = accept(old, station("TEST FM", true, "OLD MESSAGE", true))
        assertEquals(old, repeated)
        assertSame(old.station, repeated.station)
    }

    @Test
    fun signalLossAndWorkerRestartRetainCompletedText() {
        var state = complete()
        state = accept(state, station("TE", rt = "NE", stale = true))
        state =
            reduceRds(
                state,
                RdsMpxWorker.RdsWorkerResult.Decoded(
                    1,
                    RdsEvent.Status(false, "sync lost", 4, 1, 1, provenance),
                ),
            )
        assertFalse(state.locked)
        assertTrue(state.station!!.stale)
        state = reduceRds(state, RdsMpxWorker.RdsWorkerResult.Clear(2, "new segment"))
        state = accept(state, station("TE", rt = "NE"))
        assertEquals("TEST FM", state.station?.ps)
        assertEquals("OLD MESSAGE", state.station?.radioText)
    }

    @Test
    fun differentStationPiCannotInheritCompletedText() {
        val next = accept(complete(), station("NE", rt = "NEXT", pi = 0x5678))
        assertNull(next.station?.ps)
        assertNull(next.station?.radioText)
        assertEquals(0x5678, next.station?.pi)
    }

    @Test
    fun completeEmptyMessageCanReplacePreviousText() {
        val next = accept(complete(), station("TEST FM", true, "", true, ab = 1))
        assertEquals("", next.station?.radioText)
        assertTrue(next.station!!.radioTextComplete)
    }

    // Run actual protocol assembly through the display gate, including CR coverage,
    // reordered segments, repeated broadcasts, 2A/2B changes and finite full-width RT.
    @Test
    fun protocolAssemblyPublishesOnlyCompleteMessages() {
        var state = RdsState(enabled = true)
        val engine = RdsBitstreamEngine { event ->
            state = reduceRds(state, RdsMpxWorker.RdsWorkerResult.Decoded(1, event))
        }
        engine.start(MpxOrigin("live", "test", 0, 171000))
        fun group(b: Int, c: Int, d: Int) {
            fun block(word: Int, offset: Int): List<Byte> {
                val shifted = word shl 10
                var remainder = shifted
                for (i in 25 downTo 10) if (remainder and (1 shl i) != 0)
                    remainder = remainder xor (0x5b9 shl (i - 10))
                val encoded = shifted or (remainder xor offset)
                return (25 downTo 0).map { ((encoded ushr it) and 1).toByte() }
            }
            engine.bits(
                (block(0x1234, 0xfc) +
                        block(b, 0x198) +
                        block(c, if (b and 0x800 == 0) 0x168 else 0x350) +
                        block(d, 0x1b4))
                    .toByteArray()
            )
        }
        fun rt(seg: Int, text: String, ab: Int = 0) {
            group(
                0x2000 or (ab shl 4) or seg,
                (text[0].code shl 8) or text[1].code,
                (text[2].code shl 8) or text[3].code,
            )
        }
        rt(1, "O!\r ") // terminator alone is insufficient
        assertNull(state.station?.radioText)
        rt(0, "HELL")
        assertEquals("HELLO!", state.station?.radioText)
        rt(0, "NEXT", 1)
        assertEquals("HELLO!", state.station?.radioText)
        rt(1, "!\r  ", 1)
        assertEquals("NEXT!", state.station?.radioText)
        repeat(3) {
            rt(0, "NEXT", 1)
            rt(1, "!\r  ", 1)
            assertEquals("NEXT!", state.station?.radioText)
        }
        group(0x2801, 0x1234, 0x0d20) // 2B CR arrived before its first segment
        assertEquals("NEXT!", state.station?.radioText)
        group(0x2800, 0x1234, 0x4f4b)
        assertEquals("OK", state.station?.radioText)
        for (seg in 0..14) rt(seg, "ABCD", 1)
        assertEquals("OK", state.station?.radioText)
        rt(15, "ABCD", 1)
        assertEquals("ABCD".repeat(16), state.station?.radioText)
        engine.close()
    }
}
