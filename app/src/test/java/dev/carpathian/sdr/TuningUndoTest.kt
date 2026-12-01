package dev.carpathian.sdr

import dev.carpathian.sdr.core.*
import org.junit.Assert.*
import org.junit.Test

class TuningUndoTest {
    private fun snapshot(hz: Long = 145500000, zoom: Float = 7.5f) =
        SavedRadioSession(
            StationPreset(
                "last",
                "Last session",
                RadioConfig(hz, 2048000, 17),
                ReceiverSettings(
                    DemodMode.USB,
                    ssbBandwidthHz = 2400,
                    squelchEnabled = true,
                    squelchDbfs = -64,
                    amAgc = false,
                ),
                .71f,
                true,
                zoom,
                -92f,
                false,
                100,
                true,
            ),
            false,
            62f,
            false,
            "zone-id",
            "channel-id",
        )

    @Test
    fun channelUndoRetainsFullReceiverDisplayAndSelectionSnapshot() {
        val h = TuningUndo()
        h.bind("receiver")
        val before = snapshot()
        h.remember(before)
        val actual = h.peek()!!
        assertEquals(before, actual)
        assertEquals(17, actual.preset.radio.gainIndex)
        assertEquals(2048000, actual.preset.radio.sampleRate)
        assertEquals(2400, actual.preset.receiver.ssbBandwidthHz)
        assertEquals(-64, actual.preset.receiver.squelchDbfs)
        assertEquals(7.5f, actual.preset.zoom)
        assertFalse(actual.autoLevel)
        assertEquals(62f, actual.range)
        assertEquals("channel-id", actual.channel)
        assertEquals("zone-id", actual.zone)
        assertTrue(actual.preset.locked)
        assertTrue(actual.preset.muted)
        h.commit(actual)
        assertFalse(h.available)
    }

    @Test
    fun aContinuousGraphGestureKeepsItsOriginalFrequencyAndZoom() {
        val h = TuningUndo()
        h.bind("receiver")
        val before = snapshot()
        h.remember(before, 3)
        repeat(100) { h.remember(snapshot(145500100 + it.toLong(), 2f), 3) }
        assertEquals(before, h.peek())
        h.remember(snapshot(146000000), 4)
        assertEquals(146000000L, h.peek()!!.preset.radio.frequencyHz)
        h.commit(h.peek()!!)
        assertEquals(before, h.peek())
    }

    @Test
    fun rejectedRestoreDoesNotLoseCheckpointAndSourcesCannotShareHistory() {
        val h = TuningUndo()
        h.bind("IQ-1")
        val before = snapshot(145600000, 4f)
        h.remember(before)
        val source =
            RadioState(running = true, replay = true, config = RadioConfig(100000000, 2048000, 17))
        assertFalse(undoFitsSource(h.peek()!!, source))
        assertEquals(before, h.peek())
        h.commit(snapshot(145800000))
        assertEquals(before, h.peek())
        h.bind("IQ-2")
        assertNull(h.peek())
        assertFalse(h.available)
    }

    @Test
    fun capturedSourcesOnlyAllowTheirOwnRateGainAndInSpanZoom() {
        val s =
            RadioState(running = true, replay = true, config = RadioConfig(145500000, 2048000, 17))
        val inside = snapshot(145600000, 4f)
        assertTrue(undoFitsSource(inside, s))
        assertFalse(undoFitsSource(inside.copy(preset = inside.preset.copy(zoom = 1f)), s))
        assertFalse(
            undoFitsSource(
                inside.copy(
                    preset =
                        inside.preset.copy(radio = inside.preset.radio.copy(sampleRate = 1024000))
                ),
                s,
            )
        )
        assertFalse(
            undoFitsSource(
                inside.copy(
                    preset = inside.preset.copy(radio = inside.preset.radio.copy(gainIndex = null))
                ),
                s,
            )
        )
        assertTrue(undoFitsSource(snapshot(100000000), s.copy(running = false)))
    }

    @Test
    fun severalChangesUndoInOrderAndHistoryIsBoundedWithoutMutatingSnapshots() {
        val h = TuningUndo(3)
        h.bind("receiver")
        repeat(5) { h.remember(snapshot(145500000 + it.toLong())) }
        for (i in 4 downTo 2) {
            val previous = h.peek()!!
            assertEquals(145500000 + i.toLong(), previous.preset.radio.frequencyHz)
            h.commit(previous)
        }
        assertNull(h.peek())
    }
}
