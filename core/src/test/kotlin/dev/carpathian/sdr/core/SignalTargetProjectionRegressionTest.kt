package dev.carpathian.sdr.core

import dev.carpathian.sdr.core.signalid.*
import kotlin.math.abs
import kotlin.math.roundToLong
import org.junit.Assert.*
import org.junit.Test

/** Signal ID owns RF state and always uses the shared linear projection. */
class SignalTargetProjectionRegressionTest {
    private val rf = 100_000_000L
    private val rate = 2_000_000
    private val view = FrequencyViewport(2f, .5f)

    private val linearProjection = FrequencyProjection.linear(rf, rate, view)

    @Test
    fun referenceVectorHasSymmetricEdgesAndUniformFineDrag() {
        val target =
            SignalTarget.start(rf, rate, rate, rf, view)
                .zoom(2f)
                .setWidth(40_000)
                .copy(snapOn = false)
                .place(linearProjection.frequencyAt(.85).roundToLong())
        assertEquals(100_350_000L, target.selected)
        assertEquals(40_000, target.width)
        assertEquals(view, target.view)
        val box = requireNotNull(target.overlay(target.projection()))
        assertEquals(.83, box.leftEdge!!, .000001)
        assertEquals(.85, box.marker!!, .000001)
        assertEquals(.87, box.rightEdge!!, .000001)
        assertEquals(100_352_000L, target.drag(.83, .87).selected)
        assertEquals(40_000, target.drag(.83, .87).width)
        assertEquals(view, target.drag(.83, .87).view)
    }

    @Test
    fun bothEndsAndOddWidthsUseTheSameLinearScale() {
        val target =
            SignalTarget.start(rf, rate, rate, rf, view)
                .zoom(2f)
                .setWidth(40_000)
                .place(linearProjection.frequencyAt(.85).roundToLong())
        val box = requireNotNull(target.overlay(target.projection()))
        assertEquals(100_350_000L, target.selected)
        assertEquals(40_000, target.width)
        assertEquals(view, target.view)
        assertEquals(.83, box.leftEdge!!, 1e-9)
        assertEquals(.85, box.marker!!, 1e-9)
        assertEquals(.87, box.rightEdge!!, 1e-9)
        assertEquals(2000.0, targetFineDragHz(linearProjection, .83, .87), 1e-6)
        assertEquals(2000.0, targetFineDragHz(linearProjection, .13, .17), 1e-6)
        assertEquals(100_352_000L, target.drag(.83, .87).selected)
        assertEquals(100_348_000L, target.drag(.87, .83).selected)
        assertEquals(40_000, target.drag(.83, .87).width)
        val left = target.place(99_650_000L)
        val leftBox = requireNotNull(left.overlay(left.projection()))
        assertEquals(.13, leftBox.leftEdge!!, 1e-9)
        assertEquals(.15, leftBox.marker!!, 1e-9)
        assertEquals(.17, leftBox.rightEdge!!, 1e-9)
        val odd = target.setWidth(40_001)
        val oddBox = requireNotNull(odd.overlay(odd.projection()))
        assertEquals(100_329_999.5, linearProjection.frequencyAt(oddBox.leftEdge!!), 1e-6)
        assertEquals(100_370_000.5, linearProjection.frequencyAt(oddBox.rightEdge!!), 1e-6)
    }

    @Test
    fun zoomAndTargetFollowKeepBothCaptureEdgesLinear() {
        val t = SignalTarget.start(rf, rate, rate, rf, view).zoom(2f).setWidth(40_000)
        for ((hz, low, high) in
            listOf(Triple(99_100_000L, 99e6, 100e6), Triple(100_900_000L, 100e6, 101e6))) {
            val moved = t.place(hz).zoom(2f)
            val p = moved.projection()
            assertFalse(p.hasFlanks)
            assertEquals(low, p.visible.lowHz, 1e-6)
            assertEquals(high, p.visible.highHz, 1e-6)
            assertNotNull(p.screenAt(hz.toDouble()))
            assertEquals(1e6, p.visible.widthHz, 1e-6)
            assertEquals(2000.0, targetFineDragHz(p, .13, .17), 1e-6)
            assertEquals(2000.0, targetFineDragHz(p, .83, .87), 1e-6)
            val zoomed = moved.zoom(4f)
            assertFalse(zoomed.projection().hasFlanks)
            assertEquals(500_000.0, zoomed.projection().visible.widthHz, 1e-6)
            assertEquals(hz, zoomed.selected)
            assertEquals(40_000, zoomed.width)
        }
        // A draft saved by the old context picker can contain a nominal out-of-bounds focus.
        val restored = t.copy(selected = 100_900_000L, view = FrequencyViewport(2f, .95f))
        assertEquals(FrequencyViewport(2f, .75f), restored.displayViewport())
        assertFalse(restored.projection().hasFlanks)
        assertNotNull(restored.projection().screenAt(restored.selected.toDouble()))
        assertEquals(view, t.view)
    }

    private fun bins(vararg peaks: Pair<Int, Float>) =
        FloatArray(2000) { -100f }
            .also { frame ->
                for ((index, db) in peaks) for (dx in -4..4) frame[index + dx] = db - 3 * abs(dx)
            }

    @Test
    fun peakEvidenceIsFilteredByTheLinearViewportAndRemainsRfBasedAndStable() {
        // One kHz/bin. The two visible peaks are 20 bins apart and cannot be grouped.
        // Full capture 99–101 MHz; usable bandwidth is only 99.1–100.9 MHz.
        val spectrum = TargetSpectrum(rf, rate, 1_800_000)
        val avg = bins(1340 to -40f)
        val raw = bins(1360 to -30f, 1700 to -25f, 300 to -29f, 1950 to -10f)
        spectrum.update(avg, raw, 0)
        val linear = spectrum.chips(0, linearProjection)
        assertEquals(listOf(100_360_000L, 100_340_000L), linear.map { it.apex })
        assertNull(spectrum.snap(100_700_000L, 0, linearProjection))
        val fullProjection = FrequencyProjection.linear(rf, rate, FrequencyViewport())
        assertNull(spectrum.snap(100_950_000L, 0, fullProjection))
        val full = spectrum.chips(0, fullProjection)
        assertEquals(
            setOf(100_360_000L, 100_340_000L, 100_700_000L, 99_300_000L),
            full.map { it.apex }.toSet(),
        )
        assertEquals(1000.0, spectrum.binHz, 0.0)
        assertEquals(100_700_000L, spectrum.snap(100_704_000L, 0, fullProjection)!!.apex)
        val near = assertNotNullPeak(spectrum.snap(100_356_000L, 0, linearProjection))
        assertEquals(100_360_000L, near.apex)
        assertNull(spectrum.snap(100_354_000L, 0, linearProjection)) // six RF bins
        val target = SignalTarget.start(rf, rate, 1_800_000, rf, view).zoom(2f).setWidth(40_000)
        val snapped = target.withPeak(near)
        assertEquals(near.center, snapped.selected)
        assertEquals(40_000, snapped.width)
        assertEquals(near.width, snapped.setWidth(null).width)
        spectrum.update(avg, bins(), 1000)
        assertEquals(full.map { it.apex }, spectrum.chips(1000, fullProjection).map { it.apex })
        assertEquals(linear.map { it.apex }, spectrum.chips(1000, linearProjection).map { it.apex })
        spectrum.update(avg, bins(), 1500)
        assertEquals(listOf(100_340_000L), spectrum.chips(1500, linearProjection).map { it.apex })
        assertNull(spectrum.snap(100_360_000L, 1500, linearProjection))
    }

    @Test
    fun captureEdgeIsNotTheUsableAnalysisEdge() {
        val target = SignalTarget.start(rf, rate, 1_800_000, rf, view).zoom(2f).setWidth(40_000)
        val edge = target.place(100_899_000L)
        assertEquals(100_899_000L, edge.selected)
        assertEquals(2000, edge.width)
        assertTrue(edge.width < TargetWidths.MIN)
        val outside = edge.place(100_950_000L)
        assertEquals(100_900_000L, outside.selected)
        assertEquals(0, outside.width)
        assertEquals(40_000, outside.place(100_350_000L).width)
    }

    private fun assertNotNullPeak(peak: TargetPeak?): TargetPeak {
        assertNotNull(peak)
        return requireNotNull(peak)
    }
}
