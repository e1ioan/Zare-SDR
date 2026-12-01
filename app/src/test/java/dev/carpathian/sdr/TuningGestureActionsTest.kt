package dev.carpathian.sdr

import dev.carpathian.sdr.core.*
import org.junit.Assert.*
import org.junit.Test

class TuningGestureActionsTest {
    private class Harness {
        val memory = TuningGestureMemory()
        var input =
            TuningGestureSnapshot(
                RadioState(running = true, config = RadioConfig(100000000, 1024000, 14)),
                1f,
                false,
                10000,
                100000000,
                false,
                false,
                false,
                false,
            )
        var time = 100L
        var ticks = 0
        val targets = mutableListOf<Pair<Long, Boolean>>()
        val groups = mutableListOf<Long>()
        val undo = TuningUndo().also { it.bind("receiver") }
        val actions =
            TuningGestureActions(
                memory,
                { input },
                { input = input.copy(zoom = it) },
                { group ->
                    groups.add(group)
                    undo.remember(
                        SavedRadioSession(
                            StationPreset(
                                "test",
                                "Test",
                                input.radio.config.copy(frequencyHz = input.desiredHz),
                                input.radio.receiver,
                                zoom = input.zoom,
                            ),
                            true,
                            45f,
                            true,
                        ),
                        group,
                    )
                },
                { hz, record ->
                    targets.add(hz to record)
                    input = input.copy(desiredHz = hz)
                },
                { ticks++ },
                { time },
            )
    }

    @Test
    fun dragWaitsForWholeStepsAndReversesWithFingerDirection() {
        val h = Harness()
        h.actions.begin()
        repeat(3) { h.actions.transform(1f, 0.0025f) }
        assertTrue(h.targets.isEmpty())
        h.actions.transform(1f, 0.0025f)
        assertEquals(99990000L to false, h.targets.single())
        h.actions.transform(1f, -0.02f)
        assertEquals(100010000L, h.targets.last().first)
    }

    @Test
    fun fineDragAccumulatesSubHertzMotionWithoutStepTicks() {
        val h = Harness()
        h.input = h.input.copy(fine = true, step = 100000)
        repeat(3) { h.actions.transform(1f, 0.000005f) }
        assertTrue(h.targets.isEmpty())
        h.actions.transform(1f, 0.000005f)
        assertEquals(99999999L, h.targets.single().first)
        assertEquals(0, h.ticks)
    }

    @Test
    fun projectedDragKeepsDirectionStepsFineAndUndoGrouping() {
        val h = Harness()
        h.input = h.input.copy(zoom = 2f, focusContext = true)
        val rate = h.input.radio.config.sampleRate.toDouble()
        h.actions.begin()
        h.actions.transform(1f, projectedPanFraction(16_000.0, rate, h.input.zoom))
        h.actions.transform(1f, projectedPanFraction(4_000.0, rate, h.input.zoom))
        assertEquals(listOf(100010000L to false, 100020000L to false), h.targets)
        assertEquals(1, h.groups.distinct().size)
        assertEquals(100000000L, h.undo.peek()!!.preset.radio.frequencyHz)
        h.input = h.input.copy(fine = true)
        h.actions.begin()
        h.actions.transform(1f, projectedPanFraction(-1000.0, rate, h.input.zoom))
        assertEquals(100019950L to false, h.targets.last())
    }

    @Test
    fun zoomChangesDoNotTuneAndRespectBoundsAndRecordedSpan() {
        val h = Harness()
        h.actions.transform(100f, 0.4f)
        assertEquals(16f, h.input.zoom)
        assertTrue(h.targets.isEmpty())
        assertTrue(h.groups.isEmpty())
        h.actions.transform(0.001f, 0f)
        assertEquals(1f, h.input.zoom)
        h.input = h.input.copy(radio = h.input.radio.copy(replay = true, channelOffsetHz = 300000))
        h.actions.transform(1f, 0f)
        assertTrue(CenteredTuning.fits(300000, 1024000, h.input.zoom))
        h.input = h.input.copy(focusContext = true)
        h.actions.transform(.001f, 0f)
        assertEquals(1f, h.input.zoom)
        assertTrue(tuningFits(h.input.radio, 300000, 1f, true))
        assertFalse(tuningFits(h.input.radio, 500000, 1f, true))
        assertTrue(h.targets.isEmpty())
        assertTrue(h.groups.isEmpty())
    }

    @Test
    fun lockBusyAndPcmBlockBothGraphActions() {
        listOf("lock", "busy", "pcm").forEach { reason ->
            val h = Harness()
            h.input =
                when (reason) {
                    "lock" -> h.input.copy(radio = h.input.radio.copy(tuningLocked = true))
                    "busy" -> h.input.copy(busy = true)
                    else -> h.input.copy(pcm = true)
                }
            h.actions.transform(2f, 0.5f)
            h.actions.tuneOffset(100000)
            assertEquals(1f, h.input.zoom)
            assertTrue(h.targets.isEmpty())
            assertTrue(h.groups.isEmpty())
        }
    }

    @Test
    fun stoppedSourceAllowsZoomButNoGraphTuning() {
        val h = Harness()
        h.input = h.input.copy(radio = h.input.radio.copy(running = false))
        h.actions.transform(2f, 0.5f)
        h.actions.tuneOffset(100000)
        assertEquals(2f, h.input.zoom)
        assertTrue(h.targets.isEmpty())
        assertTrue(h.groups.isEmpty())
    }

    @Test
    fun pointerStartResetsRemainderAndCreatesIndependentUndoGroup() {
        val h = Harness()
        h.actions.begin()
        h.actions.transform(1f, 0.007f)
        assertTrue(h.targets.isEmpty())
        h.actions.begin()
        h.actions.transform(1f, 0.007f)
        assertTrue(h.targets.isEmpty())
        assertNotEquals(h.groups.first(), h.groups.last())
        h.actions.transform(1f, 0.004f)
        val first = h.undo.peek()!!
        assertEquals(100000000L, first.preset.radio.frequencyHz)
        h.actions.transform(1f, 0.02f)
        assertEquals(first, h.undo.peek())
        h.actions.begin()
        h.actions.transform(1f, 0.02f)
        assertNotEquals(first, h.undo.peek())
        h.undo.commit(h.undo.peek()!!)
        assertEquals(first, h.undo.peek())
    }

    @Test
    fun tickRateIsLimitedAcrossGestures() {
        val h = Harness()
        h.actions.transform(1f, 0.02f)
        assertEquals(1, h.ticks)
        h.time = 120
        h.actions.begin()
        h.actions.transform(1f, 0.02f)
        assertEquals(1, h.ticks)
        h.time = 150
        h.actions.transform(1f, 0.02f)
        assertEquals(2, h.ticks)
    }

    @Test
    fun pmrDragCanExitBothBandEdges() {
        val h = Harness()
        h.input =
            h.input.copy(
                radio = h.input.radio.copy(receiver = ReceiverSettings(DemodMode.NFM)),
                desiredHz = 446193750,
                step = 12500,
            )
        h.actions.transform(1f, -0.02f)
        assertTrue(h.targets.last().first > 446200000)
        h.actions.begin()
        h.input = h.input.copy(desiredHz = 446006250)
        h.actions.transform(1f, 0.02f)
        assertTrue(h.targets.last().first < 446000000)
    }

    @Test
    fun doubleTapPeakSelectionSkipsNonfiniteBinsAndUsesOptionalGrid() {
        val h = Harness()
        h.input =
            h.input.copy(
                radio =
                    h.input.radio.copy(
                        receiver = ReceiverSettings(DemodMode.NFM),
                        spectrumBins = floatArrayOf(Float.NaN, -10f, -90f, Float.POSITIVE_INFINITY),
                    ),
                peakSnap = true,
            )
        h.actions.tuneOffset(-255000)
        assertEquals(99744000L to true, h.targets.last())
        h.input = h.input.copy(snapTaps = true)
        h.actions.tuneOffset(-255000)
        assertEquals(99740000L, h.targets.last().first)
    }
}
