package dev.carpathian.sdr.core

import kotlin.test.*
import org.junit.Test

class ProjectedWaterfallTest {
    private val center = 100_000_000L
    private val rate = 8_192_000
    private val capture = FrequencyProjection.capture(center, rate)
    private val span = WaterfallSpan(center, rate)

    @Test
    fun singleBinCarriersSurviveBothCompressedFlanksAndSeam() {
        val focusHz = fftBinCenterHz(capture, 980, 2048) + .7 * rate / 16 / 2
        val p = FrequencyProjection.focusContext(center, rate, focusHz, 16.0)
        assertEquals(fftBinCenterHz(capture, 980, 2048), p.focus.lowHz, 1e-6)
        val width = 1080
        val raw = FloatArray(2048) { -110f }
        for (index in listOf(73, 980, 1986)) raw[index] = -20f
        raw[74] = Float.POSITIVE_INFINITY
        val peaks = PeakBins(raw)
        val mapping = ProjectedBinRanges(p, capture, raw.size, width)
        for (index in listOf(73, 980, 1986)) {
            val x = p.pixelAt(fftBinCenterHz(capture, index, raw.size), width.toDouble())!!.toInt()
            assertTrue(
                (x - 1..x + 1)
                    .filter { it in 0 until width }
                    .any { mapping.peakAt(peaks, it) == -20f },
                "carrier $index lost",
            )
        }
        val passband = RfInterval(p.focus.lowHz - 20_000, p.focus.lowHz + 20_000)
        val marker = p.screenAt(p.focus.lowHz)!!
        assertTrue(
            p.screenAt(passband.highHz)!! - marker > 10 * (marker - p.screenAt(passband.lowHz)!!)
        )
    }

    @Test
    fun zoomIntoOldRowsKeepsTwoBinsPreviouslyInOneHistoryCell() {
        val history = WaterfallHistory(rows = 192)
        val raw = FloatArray(2048) { -110f }
        raw[1024] = -20f
        raw[1026] = -30f
        history.append(raw, 0, span)
        history.append(FloatArray(2048) { -110f }, history.rowNanos, span)
        assertEquals(-20f, history.levelAt(fftBinCenterHz(capture, 1024, 2048), 1f / history.rows))
        assertEquals(-30f, history.levelAt(fftBinCenterHz(capture, 1026, 2048), 1f / history.rows))
        val width = 1080
        val renderer = ProjectedWaterfall(history.rows, width)
        val full = FrequencyProjection.focusContext(center, rate, center.toDouble(), 1.0)
        renderer.render(history, full, -110f, 100f, WaterfallPalette.ORIGINAL, 0)
        val zoomed = FrequencyProjection.focusContext(center, rate, center.toDouble(), 16.0)
        renderer.render(history, zoomed, -110f, 100f, WaterfallPalette.ORIGINAL, 0)
        fun peakPixel(i: Int) =
            zoomed.pixelAt(fftBinCenterHz(capture, i, 2048), width.toDouble())!!.toInt()
        val a = peakPixel(1024)
        val b = peakPixel(1026)
        assertTrue(b - a > 4)
        assertEquals(
            WaterfallHistory.color(-20f, -110f, 100f),
            renderer.renderedPixels()[width + a],
        )
        assertEquals(
            WaterfallHistory.color(-30f, -110f, 100f),
            renderer.renderedPixels()[width + b],
        )
        assertEquals(
            WaterfallHistory.color(-110f, -110f, 100f),
            renderer.renderedPixels()[width + peakPixel(1025)],
        )
        val version = history.version
        assertTrue(renderer.render(history, zoomed, -110f, 100f, WaterfallPalette.COOL_BLUE, 0))
        assertEquals(version, history.version)
        assertEquals(WaterfallPalette.COOL_BLUE.argb(.9f), renderer.renderedPixels()[width + a])
        assertFalse(renderer.render(history, zoomed, -110f, 100f, WaterfallPalette.COOL_BLUE, 0))
    }

    @Test
    fun tuningEitherCompressedCarrierMovesItsRetainedHistoryToCenter() {
        val h = WaterfallHistory(rows = 4, rowNanos = 100)
        val raw = FloatArray(2048) { -110f }
        raw[320] = -20f
        raw[1728] = -20f
        h.append(raw, 0, span)
        val version = h.version
        val width = 1080
        val renderer = ProjectedWaterfall(h.rows, width)
        val original = FrequencyProjection.listeningCentered(center, rate, center, 16.0)
        val peakColor = WaterfallHistory.color(-20f, -110f, 100f)
        renderer.render(h, original, -110f, 100f, WaterfallPalette.ORIGINAL, 0)
        for (bin in listOf(320, 1728)) {
            val hz = fftBinCenterHz(capture, bin, raw.size)
            val x = original.screenAt(hz)!!
            assertNotEquals(PlotRegion.FOCUS, original.regionAt(x))
            val tuned = FrequencyProjection.listeningCentered(center, rate, hz.toLong(), 16.0)
            assertEquals(.5, tuned.screenAt(hz)!!, 1e-12)
            renderer.render(h, tuned, -110f, 100f, WaterfallPalette.ORIGINAL, 0)
            assertTrue(
                (width / 2 - 1..width / 2 + 1).any { renderer.renderedPixels()[it] == peakColor }
            )
            assertEquals(version, h.version)
            assertEquals(-20f, h.levelAt(hz, 0f))
            assertEquals(2048, h.width)
        }
    }

    @Test
    fun equalWidthCarriersAndBinsKeepTheSameFootprintOnBothFocusHalves() {
        val rate = 2_048_000
        val center = 437_138_000L
        val capture = FrequencyProjection.capture(center, rate)
        val width = 1080
        // 1 kHz FFT bin spacing; two single-bin carriers, 20 kHz either side of the VFO.
        // Test the screenshot's offset as well as its mirror and the hardware center.
        for (listening in listOf(center - 487_000, center, center + 487_000)) {
            val p = FrequencyProjection.listeningCentered(center, rate, listening, 15.0)
            val midBin = ((listening - capture.lowHz) / 1000).toInt()
            val ranges = ProjectedBinRanges(p, capture, 2048, width)
            val left = PeakBins(FloatArray(2048) { if (it == midBin - 20) -20f else -110f })
            val right = PeakBins(FloatArray(2048) { if (it == midBin + 20) -20f else -110f })
            val leftPixels = (0 until width).filter { ranges.peakAt(left, it) == -20f }
            val rightPixels = (0 until width).filter { ranges.peakAt(right, it) == -20f }
            val expected = width * 1000.0 * 15 / rate
            assertTrue(kotlin.math.abs(leftPixels.size - expected) <= 1.0)
            assertTrue(kotlin.math.abs(rightPixels.size - expected) <= 1.0)
            assertTrue(kotlin.math.abs(leftPixels.size - rightPixels.size) <= 1)
            assertTrue(leftPixels.all { it < width / 2 })
            assertTrue(rightPixels.all { it > width / 2 })
        }
    }

    @Test
    fun retuneAndGapsKeepOriginalCoverageAndImmutableRows() {
        val h = WaterfallHistory(rows = 4, rowNanos = 100)
        h.append(FloatArray(2048) { -30f }, 0, span)
        val down = arrayOfNulls<WaterfallRow>(4)
        h.snapshot(down)
        h.separator()
        val next = span.copy(centerHz = center + rate / 2)
        h.append(FloatArray(2048) { -45f }, 100, next)
        val p = FrequencyProjection.focusContext(next.centerHz, rate, next.centerHz.toDouble(), 2.0)
        val r = ProjectedWaterfall(4, 400)
        val empty = 0xff000000.toInt()
        r.render(h, p, -100f, 80f, WaterfallPalette.ORIGINAL, empty)
        assertEquals(WaterfallHistory.color(-45f, -100f, 80f), r.renderedPixels()[399])
        assertTrue(r.renderedPixels().slice(400 until 800).all { it == empty })
        assertEquals(WaterfallHistory.color(-30f, -100f, 80f), r.renderedPixels()[800 + 10])
        assertEquals(empty, r.renderedPixels()[800 + 399])
        h.append(FloatArray(2048) { -50f }, 300, next)
        assertTrue(r.render(h, p, -100f, 80f, WaterfallPalette.ORIGINAL, empty))
        assertTrue(r.renderedPixels().slice(400 until 800).all { it == empty })
        assertEquals(-30f, down[0]!!.levelAt(center.toDouble()))
    }

    @Test
    fun hostRendererTiming() {
        val width = 1080
        val h = WaterfallHistory(rows = 192)
        val rng = kotlin.random.Random(251)
        repeat(h.rows) { y ->
            h.append(FloatArray(2048) { -110f + rng.nextFloat() * 55f }, y * h.rowNanos, span)
        }
        val r = ProjectedWaterfall(h.rows, width)
        fun summary(label: String, times: List<Double>) {
            val sorted = times.sorted()
            println(
                "host 2048x192 -> $width px, $label: p50=${sorted[11]} ms p95=${sorted[22]} ms, over 16.67ms=${sorted.count { it > 16.67 }}/${sorted.size}"
            )
        }
        for (enabled in listOf(false, true)) for (zoom in listOf(1f, 2f, 16f)) {
            val p =
                if (enabled)
                    FrequencyProjection.listeningCentered(center, rate, center, zoom.toDouble())
                else FrequencyProjection.linear(center, rate, FrequencyViewport(zoom))
            val times = mutableListOf<Double>()
            repeat(32) { i ->
                h.append(
                    FloatArray(2048) { -110f + rng.nextFloat() * 55f },
                    (h.version + 1) * h.rowNanos,
                    span,
                )
                val start = System.nanoTime()
                r.render(h, p, -100f, 70f, WaterfallPalette.ORIGINAL, 0)
                val ms = (System.nanoTime() - start) / 1e6
                if (i >= 8) times.add(ms)
            }
            summary("${if (enabled) "on" else "off"} ${zoom}x fixed geometry/new row", times)
        }
        for (zoom in listOf(1.0, 2.0, 16.0)) {
            val times = mutableListOf<Double>()
            repeat(32) { i ->
                val p =
                    FrequencyProjection.listeningCentered(
                        center,
                        rate,
                        center + (i % 8 - 4) * 270_000L,
                        zoom,
                    )
                val start = System.nanoTime()
                r.render(h, p, -100f, 70f, WaterfallPalette.ORIGINAL, 0)
                val ms = (System.nanoTime() - start) / 1e6
                if (i >= 8) times.add(ms)
            }
            summary("${zoom}x forced remap", times)
        }
    }
}
