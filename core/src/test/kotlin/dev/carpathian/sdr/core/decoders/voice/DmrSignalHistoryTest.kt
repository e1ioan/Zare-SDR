package dev.carpathian.sdr.core.decoders.voice

import kotlin.test.*

class DmrSignalHistoryTest {
    @Test
    fun coalescesRepeatsAndRetainsOnlyTheNewest32Groups() {
        val h = DmrSignalHistory()
        val rate = 2_000_000
        fun pos(n: Int) = VoiceDataPosition((1L shl 42) + n * 60000, 2)
        var idle = DmrIdleObservation(1, 1, 1, 0, pos(0), pos(0))
        val lc = DmrShortControl(1, 0, pos(0))
        h.observe(DmrSignalling(idle, lc, null), rate)
        idle = idle.copy(slotMask = 3, slot2Bursts = 1, last = pos(1))
        h.observe(DmrSignalling(idle, lc.copy(count = 2, last = pos(4)), null), rate)
        val rows = h.snapshot()
        assertEquals(2, rows.size)
        assertTrue(rows.all { it.repetitions == 2L })
        assertEquals(pos(0), rows[0].first)
        for (i in 1..40) h.observe(
            DmrSignalling(idle, DmrShortControl(i + 2L, i, pos(i + 5)), null),
            rate,
        )
        assertEquals(32, h.snapshot().size)
        assertEquals(40, (h.snapshot().first().observation as DmrShortControl).value)
        assertEquals(2, rows.size)
        h.clear()
        assertNull(h.latest)
        assertTrue(h.snapshot().isEmpty())
    }

    @Test
    fun preambleIsInterpretedOnlyForTheClearStandardOpcode() {
        val pre =
            DmrControlBlock(
                1,
                1,
                1,
                VoiceInputKind.REPEATER,
                VoiceDataPosition(90),
                "bd00c00300010c0018cd2f45",
            )
        assertEquals(DmrPreamble(true, true, 3, 268, 6349), pre.preamble)
        for (prefix in listOf("fd00", "bd10", "be00")) assertNull(
            pre.copy(hex = prefix + pre.hex.drop(4)).preamble
        )
    }
}
