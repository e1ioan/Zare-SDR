package dev.carpathian.sdr.core

import kotlin.math.ln
import kotlin.math.log10
import kotlin.random.Random
import org.junit.Assert.*
import org.junit.Test

class SignalPeakSnapTest {
    private val rf = 100_000_000L
    private val rate = 2_048_000
    private val count = 2048
    private val capture = FrequencyProjection.capture(rf, rate)
    private val width = 400
    private val all = 1L..Long.MAX_VALUE

    private fun projection(zoom: Double = 2.0) =
        FrequencyProjection.listeningCentered(rf, rate, rf, zoom)

    private fun hz(index: Int) = fftBinCenterHz(capture, index, count)

    private fun pixel(p: FrequencyProjection, hz: Double) = p.pixelAt(hz, width.toDouble())!!.toFloat()

    @Test
    fun nearestProminentPeakWinsOnBothFlanksAtDifferentZooms() {
        val raw = FloatArray(count) { -100f }.also {
            it[250] = -24f
            it[280] = -68f
            it[1760] = -68f
            it[1790] = -24f
        }
        val frame = SignalPeakFrame(capture, raw)
        for (zoom in listOf(2.0, 4.0, 16.0)) {
            val p = projection(zoom)
            assertEquals(hz(280), frame.nearest(p, pixel(p, hz(282)), width, 20f, all)!!, 1e-6)
            assertEquals(hz(1760), frame.nearest(p, pixel(p, hz(1758)), width, 20f, all)!!, 1e-6)
        }
        assertEquals(-68f, raw[280], 0f)
    }

    @Test
    fun narrowAndWideMeasuredPeaksAndFlatTopCenter() {
        val p = projection(8.0)
        val raw = FloatArray(count) { -100f }.also {
            it[100] = -40f
            for (i in 300..340) it[i] = -50f
            for (i in 1650..1810) it[i] = -30f - kotlin.math.abs(i - 1730) * .5f
        }
        val frame = SignalPeakFrame(capture, raw)
        for (bin in listOf(100, 320, 1730))
            assertEquals(hz(bin), frame.nearest(p, pixel(p, hz(bin)) + 1f, width, 20f, all)!!, 1e-6)
    }

    @Test
    fun noiseOnlyAndInvalidOrUnprominentBinsDoNotSnap() {
        val p = projection()
        fun pick(raw: FloatArray) = SignalPeakFrame(capture, raw).nearest(p, 30f, width, 20f, all)
        assertNull(pick(FloatArray(count) { -100f }))
        assertNull(pick(FloatArray(count) { -100f }.also { it[320] = -94f }))
        assertNull(pick(FloatArray(count) { -100f }.also { it[320] = -40f; it[321] = Float.NaN }))
        assertNull(pick(FloatArray(count) { Float.NaN }))
        // Raw white-noise power has exponential, not Gaussian, statistics in linear units.
        for (seed in 0..31) {
            val random = Random(seed)
            val noise = FloatArray(count) { (-100 + 10 * log10(-ln(1 - random.nextDouble()))).toFloat() }
            assertNull("noise seed $seed", pick(noise))
        }
    }

    @Test
    fun seamSearchUsesScreenDistanceAndExactRadiusNotRawHzDistance() {
        val p = projection()
        val left = ((p.frequencyAtPixel(55.0, width.toDouble()) - capture.lowHz) / 1000).toInt()
        val right = ((p.frequencyAtPixel(70.0, width.toDouble()) - capture.lowHz) / 1000).toInt()
        val raw = FloatArray(count) { -100f }.also { it[left] = -68f; it[right] = -30f }
        val frame = SignalPeakFrame(capture, raw)
        assertEquals(hz(left), frame.nearest(p, 59f, width, 20f, all)!!, 1e-6)
        assertNull(frame.nearest(p, 59f, width, 1f, all))
        assertEquals(hz(right), frame.nearest(p, 59f, width, 20f, hz(right).toLong()..rf)!!, 1e-6)
        assertNull(frame.nearest(p, 59f, width, 20f, (rf + 1)..Long.MAX_VALUE))
    }

    @Test
    fun historicalFrameRetainsOriginalRateCenterAndRenderedRowAcrossRingAdvance() {
        val p = projection()
        val history = WaterfallHistory(width = count, rows = 4, rowNanos = 100)
        val oldSpan = WaterfallSpan(rf - 200_000, 1_024_000)
        val old = FloatArray(count) { -100f }.also { it[256] = -30f }
        val oldHz = fftBinCenterHz(oldSpan.capture, 256, count)
        history.append(old, 0, oldSpan)
        val renderer = ProjectedWaterfall(history.rows, width)
        assertNull(renderer.renderedRowAt(history, p, .1f))
        renderer.render(history, p, -110f, 100f, WaterfallPalette.ORIGINAL, 0)
        val drawn = requireNotNull(renderer.renderedRowAt(history, p, .1f))
        val frame = SignalPeakFrame(drawn)
        // The old signal is no longer transmitting, and a retune has inserted a gap.
        history.separator()
        history.append(FloatArray(count) { -100f }, 100, WaterfallSpan(rf, rate))
        assertSame(drawn, renderer.renderedRowAt(history, p, .1f))
        assertEquals(oldHz, frame.nearest(p, pixel(p, oldHz), width, 20f, all)!!, 1e-6)
        renderer.render(history, p, -110f, 100f, WaterfallPalette.ORIGINAL, 0)
        assertNull(renderer.renderedRowAt(history, p, .3f))
        assertNull(renderer.renderedRowAt(history, projection(4.0), .6f))
        assertNull(renderer.renderedRowAt(history, p, 1f))
        val historical = requireNotNull(renderer.renderedRowAt(history, p, .6f))
        assertSame(drawn, historical)
        assertEquals(oldHz, SignalPeakFrame(historical).nearest(p, pixel(p, oldHz), width, 20f, all)!!, 1e-6)
        assertNull(frame.nearest(p, 5f, width, 20f, all)) // blank area outside old capture
    }

    @Test
    fun visibleHistoricalPeakOutsideCurrentCaptureRespectsReceiverRange() {
        val p = FrequencyProjection.listeningCentered(rf, rate, 99_000_000, 2.0)
        val span = WaterfallSpan(98_800_000, 1_024_000)
        val row = WaterfallRow(span, PeakBins(FloatArray(count) { if (it == 524) -30f else -100f }))
        val peak = fftBinCenterHz(span.capture, 524, count)
        assertTrue(peak < p.capture.lowHz)
        val x = pixel(p, peak)
        assertEquals(PlotRegion.LEFT, p.regionAt(x.toDouble() / width))
        val frame = SignalPeakFrame(row)
        assertEquals(peak, frame.nearest(p, x, width, 20f, all)!!, 1e-6)
        assertNull(frame.nearest(p, x, width, 20f, p.capture.lowHz.toLong()..p.capture.highHz.toLong()))
    }
}
