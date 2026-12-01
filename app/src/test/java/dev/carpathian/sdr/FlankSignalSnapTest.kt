package dev.carpathian.sdr

import dev.carpathian.sdr.core.*
import org.junit.Assert.*
import org.junit.Test

class FlankSignalSnapTest {
    private val rf = 100_000_000L
    private val rate = 2_048_000
    private val projection = FrequencyProjection.listeningCentered(rf, rate, rf, 2.0)
    private val width = 400
    private val peakHz = 99_357_000.0
    private val x = projection.pixelAt(peakHz, width.toDouble())!!.toFloat() + 3f
    private val frame = SignalPeakFrame(
        projection.capture,
        FloatArray(2048) { if (it == 381) -40f else -100f },
    )

    @Test
    fun onlyFlankSingleTapUsesPeakAndMissingOrDisabledFallsBack() {
        val tuned = mutableListOf<Pair<Double, Boolean>>()
        val normal = mutableListOf<Double>()
        val actions = FocusGraphActions(
            projection,
            { _, _, _ -> },
            { normal.add(it) },
            dragHz = {},
            pinch = {},
            signalSnap = FlankSignalSnap(frame, 1L..Long.MAX_VALUE),
            tuneFlank = { hz, peak -> tuned.add(hz to peak) },
        )
        FocusGraphGesture(actions, width, x).tuneFlankAt(x, 20f)
        assertEquals(peakHz to true, tuned.single())
        val touched = projection.frequencyAtPixel(x.toDouble(), width.toDouble())
        for (snap in listOf(null, FlankSignalSnap(null, 1L..Long.MAX_VALUE))) {
            FocusGraphGesture(actions.copy(signalSnap = snap), width, x).tuneFlankAt(x, 20f)
            assertEquals(touched to false, tuned.last())
        }
        FocusGraphGesture(actions, width, 200f).tuneFlankAt(200f, 20f)
        assertEquals(3, tuned.size)
        FocusGraphGesture(actions, width, x).tuneAt(x)
        assertEquals(touched, normal.single(), 1e-6) // double tap stays ordinary
    }

    @Test
    fun measuredPeakPassesOnceToExistingUndoSelectionWithoutLegacyPeakOrGridOverride() {
        var input = TuningGestureSnapshot(
            radio = RadioState(running = true, config = RadioConfig(rf, rate),
                spectrumBins = FloatArray(2048) { if (it == 381) -10f else -100f }),
            zoom = 2f, fine = false, step = 12_500, desiredHz = rf,
            busy = false, pcm = false, peakSnap = true, snapTaps = true, focusContext = true,
        )
        val selections = mutableListOf<Pair<Long, Boolean>>()
        val actions = TuningGestureActions(TuningGestureMemory(), { input }, {}, {},
            { hz, undo -> selections.add(hz to undo) }, {}, { 0L })
        val offset = -644_321
        actions.tuneFlankOffset(offset, true)
        assertEquals((rf + offset) to true, selections.single())
        actions.tuneFlankOffset(offset, false)
        assertEquals(99_350_000L to true, selections.last()) // separate graph step preference
        input = input.copy(snapTaps = false)
        actions.tuneFlankOffset(offset, false)
        assertEquals((rf + offset) to true, selections.last())
        for (blocked in listOf(
            input.copy(radio = input.radio.copy(tuningLocked = true)),
            input.copy(radio = input.radio.copy(running = false)),
            input.copy(busy = true), input.copy(pcm = true),
        )) {
            input = blocked
            actions.tuneFlankOffset(offset, true)
            actions.tuneFlankOffset(offset, false)
        }
        assertEquals(3, selections.size)
    }

    @Test
    fun actualHistoricalPeakCanTuneButBlankContextFallbackCannot() {
        val p = FrequencyProjection.listeningCentered(rf, rate, 99_000_000, 2.0)
        val span = WaterfallSpan(98_800_000, 1_024_000)
        val row = WaterfallRow(span, PeakBins(FloatArray(2048) { if (it == 524) -30f else -100f }))
        val peak = fftBinCenterHz(span.capture, 524, 2048)
        val touch = p.pixelAt(peak, width.toDouble())!!.toFloat()
        val tuned = mutableListOf<Pair<Double, Boolean>>()
        val actions = FocusGraphActions(p, { _, _, _ -> }, { fail("Unexpected tune") },
            dragHz = {}, pinch = {}, signalSnap = FlankSignalSnap(SignalPeakFrame(row), 1L..Long.MAX_VALUE),
            tuneFlank = { hz, selected -> tuned.add(hz to selected) })
        FocusGraphGesture(actions, width, touch).tuneFlankAt(touch, 20f)
        assertEquals(peak to true, tuned.single())
        FocusGraphGesture(actions.copy(signalSnap = null), width, touch).tuneFlankAt(touch, 20f)
        assertEquals(1, tuned.size)
    }
}
