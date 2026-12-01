package dev.carpathian.sdr.core

import dev.carpathian.sdr.core.signalid.*
import org.junit.Assert.*
import org.junit.Test

class SignalTargetTest {
    private val rf = 433_920_000L
    private val rate = 256_000
    private val view = FrequencyViewport()
    private val projection = FrequencyProjection.linear(rf, rate, view)

    private fun spectrum(vararg points: Pair<Int, Float>) =
        FloatArray(256) { -90f }.also { a -> points.forEach { (i, x) -> a[i] = x } }

    @Test
    fun nearestProminentPeakAndInterpolatedWidth() {
        val s = TargetSpectrum(rf, rate, rate)
        val a =
            spectrum(124 to -72f, 125 to -60f, 126 to -72f, 130 to -68f, 131 to -30f, 132 to -68f)
        s.update(a, a, 0)
        val p = s.snap(rf - 1000, 0, projection)!!
        assertEquals(rf - 3000, p.apex)
        assertEquals(1667, p.width)
        assertEquals(rf + 3000, s.chips(0, projection).first().apex)
        assertNull(s.snap(rf - 18000, 0, projection))
    }

    @Test
    fun sameSpectrumLobesHoldExpiryAndEdges() {
        val s = TargetSpectrum(rf, rate, rate)
        val a = spectrum(126 to -43f, 127 to -45f, 128 to -48f, 129 to -46f, 130 to -44f)
        val quiet = spectrum()
        s.update(quiet, a, 0)
        assertEquals(rf.toDouble(), s.snap(rf - 1000, 500, projection)!!.center.toDouble(), 150.0)
        s.update(quiet, quiet, 600)
        assertNotNull(s.snap(rf, 800, projection))
        assertNull(s.snap(rf, 2000, projection))
        val flat = spectrum(126 to -45f, 127 to -45f, 128 to -45f, 129 to -45f)
        s.update(flat, flat, 2100)
        assertTrue(s.snap(rf, 2100, projection)!!.width!! >= 3000)
        val edge = spectrum(1 to -42f, 0 to -50f, 2 to -55f)
        s.update(edge, edge, 4000)
        assertNull(s.snap(rf - 127000, 4000, projection)!!.width)
    }

    @Test
    fun isolatedViewportAndStableChips() {
        val original = FrequencyViewport(2f, .55f)
        val t = SignalTarget.start(rf, rate, rate, rf, original).setWidth(12500)
        val other = t.drag(0.0, .25).nudge(6250).zoom(12f)
        assertEquals(rf + 7050, other.selected)
        assertEquals(12500, other.width)
        assertEquals(.55f, original.center)
        assertTrue(
            other.view.screen((.5 + (other.selected - rf).toDouble() / rate).toFloat()) in 0f..1f
        )
        val s = TargetSpectrum(rf, rate, rate)
        val p = spectrum(100 to -40f, 150 to -41f)
        s.update(p, p, 0)
        val first = s.chips(0, projection).first().apex
        val q = spectrum(100 to -41f, 150 to -40f)
        s.update(q, q, 1000)
        assertEquals(first, s.chips(1000, projection).first().apex)
        val noiseOnly = TargetSpectrum(rf, rate, rate)
        val jitter = FloatArray(256) { i -> -90f + 3.4f * kotlin.math.sin(i * 1.94).toFloat() }
        noiseOnly.update(jitter, jitter, 0)
        assertTrue(noiseOnly.chips(0, projection).isEmpty())
        assertNull(noiseOnly.snap(rf, 0, projection))
        assertNull(TargetSpectrum(rf, rate, rate).snap(rf, 0, projection))
        assertEquals(other.selected + 6250, other.copy(snapOn = false).nudge(6250).selected)
    }

    @Test
    fun manualPlacementRepeatedNudgesAndRotationRestore() {
        val prior = FrequencyViewport(2f, .55f)
        val entry =
            SignalTarget.start(rf, rate, rate, rf, prior).copy(snapOn = false).setWidth(9051)
        var moved = entry
        repeat(11) { moved = moved.nudge(6250) }
        assertEquals(rf + 68750, moved.selected)
        repeat(11) { moved = moved.nudge(-6250) }
        assertEquals(rf, moved.selected)
        val zoomed = moved.zoom(12f)
        // Recreate using the same primitive fields saved by the dialog on rotation.
        val restored =
            SignalTarget.start(rf, rate, rate, rf, prior)
                .copy(
                    selected = zoomed.selected,
                    width = zoomed.width,
                    view = FrequencyViewport(zoomed.view.zoom, zoomed.view.center),
                    manualWidth = zoomed.manualWidth,
                    snapOn = zoomed.snapOn,
                    measured = zoomed.measured,
                )
        assertEquals(zoomed, restored)
        assertEquals(9051, restored.zoom(2f).width)
        assertEquals(prior, FrequencyViewport(2f, .55f))
        assertEquals(rf, SignalTarget.start(rf, 2501, 2501, rf, prior).setWidth(2501).selected)
    }

    @Test
    fun logarithmicWidthAndEdgesPreserveMarkerAndZoom() {
        val t = SignalTarget.start(rf, 8_192_000, 8_192_000, rf, view)
        val a = t.slide(0f)
        val b = t.slide(1f)
        val mid = t.slide(.5f)
        assertEquals(TargetWidths.MIN, a.width)
        assertEquals(TargetWidths.MAX, b.width)
        assertEquals(70711, mid.width)
        assertEquals(.5, mid.sliderPosition.toDouble(), .0001)
        listOf(a, b, mid).forEach {
            assertEquals(t.view, it.view)
            assertEquals(t.selected, it.selected)
            assertTrue(it.manual)
        }
        assertEquals(26998, t.setWidth(26998).width)
        assertEquals(27000, t.setWidth(27000).width)
        val selected = t.setWidth(26998).withPeak(TargetPeak(rf, rf, -42f, 13205, 10L))
        assertEquals(26998, selected.width)
        assertEquals(13205, selected.setWidth(null).width)
        val edge = selected.place(rf + t.span / 2 - 1250)
        assertEquals(2500, edge.width)
        assertEquals(edge, edge.slide(.5f))
        val outside = edge.nudge(44)
        assertEquals(2412, outside.width)
        assertEquals(26998, outside.place(rf).width)
        val narrow = SignalTarget.start(rf, 2400, 2400, rf, view)
        assertEquals(2400, narrow.setWidth(null).width)
        assertEquals(0f, narrow.sliderPosition)
    }
}
