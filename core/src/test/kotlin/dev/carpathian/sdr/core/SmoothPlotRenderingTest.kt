package dev.carpathian.sdr.core

import kotlin.math.abs
import kotlin.test.*
import org.junit.Test

class SmoothPlotRenderingTest {
    private val rf = 100_000_000L
    private val rate = 2_000_000
    private val capture = FrequencyProjection.capture(rf, rate)

    @Test
    fun compressedAndOneBinPerPixelRetainOriginalReduction() {
        val count = 256
        val raw = FloatArray(count) { if (it % 7 == 0) -20f else -100f + it % 19 }
        val bins = PeakBins(raw)
        for ((p, width) in listOf(
            FrequencyProjection.listeningCentered(rf, rate, rf, 2.0) to 32,
            FrequencyProjection.linear(rf, rate, FrequencyViewport()) to count,
        )) {
            val legacy = ProjectedBinRanges(p, capture, count, width)
            val spectrum = ProjectedSpectrum(p, capture, count, width)
            assertEquals(width, spectrum.size)
            for (x in 0 until width) {
                assertEquals((x + .5f) / width, spectrum.xAt(x), 1e-6f)
                assertEquals(legacy.peakAt(bins, x), spectrum.levelAt(bins, x))
                assertEquals(legacy.peakAt(bins, x), legacy.waterfallAt(bins, x))
            }
        }
    }

    @Test
    fun expandedTracePassesThroughEachBinAndIsMonotoneBetweenKnots() {
        val raw = floatArrayOf(-90f, -20f, -80f, -30f, -30f, -95f, -60f, -100f)
        val bins = PeakBins(raw)
        val p = FrequencyProjection.linear(rf, rate, FrequencyViewport())
        // Deliberately nonintegral pixels/bin so original knots do not land on pixel centers.
        val width = 257
        val trace = ProjectedSpectrum(p, capture, raw.size, width)
        for (i in raw.indices) {
            val knot = (0 until trace.size).first { abs(trace.xAt(it) - i / raw.size.toFloat()) < 1e-7f }
            assertEquals(raw[i], trace.levelAt(bins, knot))
        }
        for (bin in 0 until raw.lastIndex) {
            val a = raw[bin]
            val b = raw[bin + 1]
            val points = (0 until trace.size).filter {
                val x = trace.xAt(it) * raw.size
                x >= bin && x <= bin + 1
            }
            var prev = a
            for (i in points) {
                val db = trace.levelAt(bins, i)
                assertTrue(db in minOf(a, b)..maxOf(a, b))
                assertTrue(if (a <= b) db >= prev else db <= prev)
                prev = db
            }
            assertEquals(b, prev)
        }
        for (i in 1 until trace.size) {
            assertTrue(trace.xAt(i) > trace.xAt(i - 1))
            assertTrue((trace.xAt(i) - trace.xAt(i - 1)) * width <= 1.0001f)
        }
        // Known PCHIP endpoint derivative: (0,1,0) reaches .75 at x=.5, not .5.
        assertEquals(.75f, MonotoneBinCurve.at(PeakBins(floatArrayOf(0f, 1f, 0f)), 0, .5f))
        assertEquals(-90f, raw[0]) // Display never changes the source values.
    }

    @Test
    fun flatFloorHasNoRippleAcrossEitherMixedResolutionSeam() {
        val count = 2048
        val width = 1081
        val p = FrequencyProjection.listeningCentered(rf, rate, rf + 250_000, 16.0)
        val bins = PeakBins(FloatArray(count) { -91f })
        val trace = ProjectedSpectrum(p, capture, count, width)
        val waterfall = ProjectedBinRanges(p, capture, count, width)
        assertTrue(trace.size > width) // compressed flanks, extra native knots in focus
        for (i in 0 until trace.size) {
            assertEquals(-91f, trace.levelAt(bins, i))
            if (i > 0) {
                assertTrue(trace.xAt(i) >= trace.xAt(i - 1))
                assertTrue((trace.xAt(i) - trace.xAt(i - 1)) * width <= 1.0002f)
            }
        }
        for (seam in p.flankSeams) assertTrue((0 until trace.size).any {
            abs(trace.xAt(it).toDouble() - seam.right) < 1e-7
        })
        for (x in 0 until width) assertEquals(-91f, waterfall.waterfallAt(bins, x))
    }

    @Test
    fun singleBinPeaksRemainVisibleAtEveryZoomIncludingSeamsAndFlanks() {
        val count = 2000
        val width = 1081
        for (zoom in listOf(1.0, 2.0, 3.0, 8.0, 16.0)) {
            val p = FrequencyProjection.listeningCentered(rf, rate, rf, zoom)
            val trace = ProjectedSpectrum(p, capture, count, width)
            val waterfall = ProjectedBinRanges(p, capture, count, width)
            val indices = mutableSetOf(30, 250, 1000, 1750, 1980)
            for (seam in p.flankSeams) {
                val knot = ((seam.rf.highHz - capture.lowHz) / 1000).toInt()
                indices.addAll(listOf(knot - 1, knot, knot + 1))
            }
            for (bin in indices) {
                val bins = PeakBins(FloatArray(count) { if (it == bin) -15f else -105f })
                assertTrue((0 until trace.size).any { trace.levelAt(bins, it) == -15f }, "trace zoom=$zoom bin=$bin")
                assertTrue((0 until width).any { waterfall.waterfallAt(bins, it) == -15f }, "waterfall zoom=$zoom bin=$bin")
                assertTrue((0 until trace.size).all { trace.levelAt(bins, it) in -105f..-15f })
                assertTrue((0 until width).all { waterfall.waterfallAt(bins, it) in -105f..-15f })
            }
        }
        // At 2x the two focus seams are exactly native bin centers, and each is a measured knot.
        val p = FrequencyProjection.listeningCentered(rf, rate, rf, 2.0)
        val trace = ProjectedSpectrum(p, capture, count, width)
        val raw = FloatArray(count) { -100f }.also { it[650] = -20f; it[1350] = -30f }
        val bins = PeakBins(raw)
        for ((x, expected) in listOf(.15f to -20f, .85f to -30f)) {
            val at = (0 until trace.size).first { abs(trace.xAt(it) - x) < 1e-7f }
            assertEquals(expected, trace.levelAt(bins, at))
        }
    }

    @Test
    fun waterfallInterpolatesLevelsBeforeColorMappingAndOnlyWithinARow() {
        val raw = floatArrayOf(-100f, -40f, -100f, -80f)
        val bins = PeakBins(raw)
        val p = FrequencyProjection.linear(rf, rate, FrequencyViewport())
        val width = 64
        val ranges = ProjectedBinRanges(p, capture, raw.size, width)
        val expected = -100f + 60f * (8.5f / 16)
        assertEquals(expected, ranges.waterfallAt(bins, 8), 1e-6f)
        assertEquals(-40f, ranges.waterfallAt(bins, 16)) // measured peak
        assertEquals(-100f, ranges.waterfallAt(bins, 32)) // measured valley
        assertEquals(-80f, ranges.waterfallAt(bins, 63)) // physical edge, no extrapolation
        val history = WaterfallHistory(width = raw.size, rows = 4, rowNanos = 100)
        val span = WaterfallSpan(rf, rate)
        history.append(raw, 0, span)
        history.separator()
        history.append(FloatArray(raw.size) { -90f }, 100, span)
        val originalVersion = history.version
        val renderer = ProjectedWaterfall(history.rows, width)
        val empty = 0xff000000.toInt()
        renderer.render(history, p, -110f, 100f, WaterfallPalette.ORIGINAL, empty)
        assertEquals(WaterfallHistory.color(expected, -110f, 100f), renderer.renderedPixels()[2 * width + 8])
        assertTrue(renderer.renderedPixels().slice(width until 2 * width).all { it == empty })
        assertEquals(WaterfallHistory.color(-90f, -110f, 100f), renderer.renderedPixels()[8])
        // A nonlinear palette must receive the interpolated level, not blended ARGB colors.
        val palette = WaterfallPalette.COOL_BLUE
        renderer.render(history, p, -110f, 100f, palette, empty)
        assertEquals(palette.argb((expected + 110f) / 100f), renderer.renderedPixels()[2 * width + 8])
        assertEquals(originalVersion, history.version)
        assertEquals(-40f, history.levelAt(99_500_000.0, .5f))
    }

    @Test
    fun expandedPlotsDoNotBridgeNonfiniteBinsOrInventOutOfCaptureData() {
        val raw = floatArrayOf(-90f, -30f, Float.NaN, -50f, -80f)
        val bins = PeakBins(raw)
        assertTrue(MonotoneBinCurve.at(bins, 1, .5f).isNaN())
        assertTrue(MonotoneBinCurve.at(bins, 2, .5f).isNaN())
        val p = FrequencyProjection.linear(rf, rate, FrequencyViewport(1f, .25f))
        val width = 200
        val trace = ProjectedSpectrum(p, capture, raw.size, width)
        val waterfall = ProjectedBinRanges(p, capture, raw.size, width)
        assertEquals(.25f, trace.xAt(0), 1e-6f)
        assertTrue((0 until 50).all { waterfall.waterfallAt(bins, it).isNaN() })
        val gapHz = capture.lowHz + 1.5 * rate / raw.size
        val gapX = p.pixelAt(gapHz, width.toDouble())!!.toInt()
        assertTrue(waterfall.waterfallAt(bins, gapX).isNaN())
        val invalid = (0 until trace.size).filter { trace.levelAt(bins, it).isNaN() }
        assertTrue(invalid.isNotEmpty())
        assertTrue((0 until trace.size).any { trace.levelAt(bins, it) == -30f })
        assertTrue((0 until trace.size).any { trace.levelAt(bins, it) == -50f })
    }

    @Test
    fun independentLinearPickerRetainsNativeKnotsAtMaximumZoom() {
        val count = 2048
        val width = 1921
        val p = FrequencyProjection.linear(rf, rate, FrequencyViewport(16f, .625f))
        val raw = FloatArray(count) { -90f }.also { it[1250] = -10f }
        val bins = PeakBins(raw)
        val trace = ProjectedSpectrum(p, capture, count, width)
        val waterfall = ProjectedBinRanges(p, capture, count, width)
        val expected = p.screenAt(fftBinCenterHz(capture, 1250, count))!!.toFloat()
        val knot = (0 until trace.size).first { abs(trace.xAt(it) - expected) < 1e-7f }
        assertEquals(-10f, trace.levelAt(bins, knot))
        assertEquals(-10f, waterfall.waterfallAt(bins, (expected * width).toInt()))
        assertEquals(1, p.segments.size)
        assertEquals(125_000.0, p.visible.widthHz)
    }

    @Test
    fun asymmetricCaptureEdgesAndFractionalBinSeamsPreservePeaks() {
        val center = 1_999_999_999L
        val rate = 2_048_000
        val count = 2048
        val width = 1081
        val capture = FrequencyProjection.capture(center, rate)
        for (offset in listOf(-1_010_123L, -231_567L, 318_123L, 1_010_123L)) {
            for (zoom in listOf(1.0, 1.999, 2.001, 15.9, 16.0)) {
                val p = FrequencyProjection.listeningCentered(center, rate, center + offset, zoom)
                val trace = ProjectedSpectrum(p, capture, count, width)
                val waterfall = ProjectedBinRanges(p, capture, count, width)
                val indices = mutableSetOf(0, 1, count / 2, count - 2, count - 1)
                for (seam in p.flankSeams) {
                    val bin = ((seam.rf.highHz - capture.lowHz) * count / capture.widthHz).toInt()
                    for (i in bin - 2..bin + 2) if (i in 0 until count) indices.add(i)
                }
                for (bin in indices) {
                    val values = FloatArray(count) { if (it == bin) -12f else -107f }
                    val bins = PeakBins(values)
                    assertTrue(
                        (0 until trace.size).any { trace.levelAt(bins, it) == -12f },
                        "spectrum peak: offset=$offset zoom=$zoom bin=$bin",
                    )
                    assertTrue(
                        (0 until width).any { waterfall.waterfallAt(bins, it) == -12f },
                        "waterfall peak: offset=$offset zoom=$zoom bin=$bin",
                    )
                    for (i in 0 until trace.size)
                        assertTrue(trace.levelAt(bins, i) in -107f..-12f)
                    for (i in 0 until width) {
                        val pixel = p.pixelInterval(i, width)
                        val value = waterfall.waterfallAt(bins, i)
                        if (pixel.lowHz >= capture.highHz || pixel.highHz <= capture.lowHz)
                            assertTrue(value.isNaN(), "out-of-capture pixel $i")
                        else assertTrue(value in -107f..-12f)
                    }
                }
                val lo = p.screenAt(capture.lowHz)!!.toFloat()
                val hi = p.screenAt(capture.highHz)!!.toFloat()
                for (i in 0 until trace.size) {
                    assertTrue(trace.xAt(i) in lo..hi)
                    if (i > 0) assertTrue(trace.xAt(i) >= trace.xAt(i - 1))
                }
            }
        }
    }

    @Test
    fun hostSpectrumSamplingTiming() {
        val count = 2048
        val width = 1080
        val rng = kotlin.random.Random(270)
        val bins = PeakBins(FloatArray(count) { -110f + rng.nextFloat() * 55f })
        for (zoom in listOf(1.0, 2.0, 16.0)) {
            val p = FrequencyProjection.listeningCentered(rf, rate, rf, zoom)
            val old = ProjectedBinRanges(p, capture, count, width)
            val trace = ProjectedSpectrum(p, capture, count, width)
            val before = DoubleArray(100)
            val after = DoubleArray(100)
            var checksum = 0.0
            repeat(400) { i ->
                var start = System.nanoTime()
                for (x in 0 until width) checksum += old.peakAt(bins, x)
                val legacy = (System.nanoTime() - start) / 1e6
                start = System.nanoTime()
                for (x in 0 until trace.size) checksum += trace.levelAt(bins, x)
                val smooth = (System.nanoTime() - start) / 1e6
                if (i >= 300) {
                    before[i - 300] = legacy
                    after[i - 300] = smooth
                }
            }
            before.sort()
            after.sort()
            assertTrue(checksum.isFinite())
            println(
                "host spectrum $zoom x $width px (${trace.size} points): legacy p50/p95=${before[49]}/${before[94]} ms, smooth=${after[49]}/${after[94]} ms"
            )
        }
    }
}
