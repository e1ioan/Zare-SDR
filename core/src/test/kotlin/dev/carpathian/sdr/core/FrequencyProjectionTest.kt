package dev.carpathian.sdr.core

import kotlin.math.abs
import kotlin.test.*
import org.junit.Test

class FrequencyProjectionTest {
    @Test
    fun receiverListeningFrequencyIsAlwaysAtCenterWithoutLosingCapture() {
        val center = 100_000_000L
        val rate = 2_000_000
        for (zoom in listOf(1.0, 1.00001, 2.0, 16.0)) {
            for (offset in
                listOf(-999_999L, -800_000L, -350_000L, 0L, 350_000L, 800_000L, 999_999L)) {
                val listening = center + offset
                val p = FrequencyProjection.listeningCentered(center, rate, listening, zoom)
                assertEquals(.5, p.screenAt(listening.toDouble())!!, 1e-12)
                assertEquals(listening.toDouble(), p.frequencyAt(.5), 1e-6)
                assertEquals(p.capture, p.visible.intersect(p.capture))
                assertEquals(minOf(p.capture.lowHz, listening - rate / (2 * zoom)), p.visible.lowHz)
                assertEquals(
                    maxOf(p.capture.highHz, listening + rate / (2 * zoom)),
                    p.visible.highHz,
                )
                assertEquals(0.0, p.screenAt(p.visible.lowHz)!!, 1e-12)
                assertEquals(1.0, p.screenAt(p.visible.highHz)!!, 1e-12)
                assertEquals(zoom > 1, p.hasFlanks)
                assertEquals(
                    if (zoom == 1.0) p.visible.widthHz else .7 * rate / zoom,
                    p.focus.widthHz,
                    1e-5,
                )
                assertEquals(if (zoom == 1.0) 0 else 2, p.flankSeams.size)
                assertEquals(PlotRegion.FOCUS, p.regionAt(.5))
                assertTrue(p.segments.all { it.rf.widthHz > 0 && it.left < it.right })
                for ((a, b) in p.segments.zipWithNext()) {
                    assertEquals(a.right, b.left)
                    assertEquals(a.rf.highHz, b.rf.lowHz)
                }
                for (i in 0..1000) {
                    val x = i / 1000.0
                    val hz = p.frequencyAt(x)
                    assertEquals(hz, p.frequencyAt(p.screenAt(hz)!!), 1e-6)
                    if (i > 0) assertTrue(hz > p.frequencyAt((i - 1) / 1000.0))
                }
            }
        }
    }

    @Test
    fun receiverFocusHasOneFixedScaleAndSymmetricPassbandAtEveryOffset() {
        val rate = 2_048_000
        // Reproduce the reported RSP1B screenshot: 436.114–438.162 MHz capture,
        // listening at 437.625 MHz, around a 95 kHz focus.
        val center = 437_138_000L
        val listeningFrequencies =
            listOf(center - 1_024_000, center - 487_000, center, 437_625_000L, center + 1_024_000)
        for (zoom in listOf(1.0, 2.0, 15.0, 16.0)) {
            for (listening in listeningFrequencies) {
                val p = FrequencyProjection.listeningCentered(center, rate, listening, zoom)
                val hzPerScreen = rate / zoom
                val focus = p.segments[1]
                assertEquals(PlotRegion.FOCUS, focus.region)
                assertEquals(.15, focus.left, 1e-12)
                assertEquals(.85, focus.right, 1e-12)
                assertEquals(listening - .35 * hzPerScreen, focus.rf.lowHz, 1e-6)
                assertEquals(listening + .35 * hzPerScreen, focus.rf.highHz, 1e-6)
                // The entire focus is one affine mapping, not two unequal half-scales.
                for (x in listOf(.15, .2, .3, .4, .5, .6, .7, .8, .85)) {
                    assertEquals(listening + (x - .5) * hzPerScreen, p.frequencyAt(x), 1e-6)
                }
                // A 12.5 kHz NFM filter keeps equal halves and constant pixel width.
                val l = p.screenAt(listening - 6_250.0)!!
                val r = p.screenAt(listening + 6_250.0)!!
                assertEquals(.5 - l, r - .5, 1e-10)
                assertEquals(12_500.0 / hzPerScreen, r - l, 1e-10)
                // Each flank can only compress relative to the focus, never magnify it.
                assertTrue(p.segments.first().rf.widthHz >= .15 * hzPerScreen - 1e-6)
                assertTrue(p.segments.last().rf.widthHz >= .15 * hzPerScreen - 1e-6)
            }
        }
    }

    @Test
    fun movingListeningFrequencyCompressesLongerSideAndStretchesShorterSide() {
        val initial =
            FrequencyProjection.listeningCentered(100_000_000, 2_000_000, 100_000_000, 2.0)
        val right = FrequencyProjection.listeningCentered(100_000_000, 2_000_000, 100_600_000, 2.0)
        val left = FrequencyProjection.listeningCentered(100_000_000, 2_000_000, 99_400_000, 2.0)
        assertEquals(100.6e6, right.frequencyAt(.5), 1e-6)
        assertTrue(right.segments.first().rf.widthHz > initial.segments.first().rf.widthHz)
        assertTrue(right.segments.last().rf.widthHz < initial.segments.last().rf.widthHz)
        assertTrue(left.segments.first().rf.widthHz < initial.segments.first().rf.widthHz)
        assertTrue(left.segments.last().rf.widthHz > initial.segments.last().rf.widthHz)
        // Tapping a flank maps the old absolute frequency to the new center, not an old pixel.
        val tapped = initial.frequencyAt(.93).toLong()
        val tuned = FrequencyProjection.listeningCentered(100_000_000, 2_000_000, tapped, 2.0)
        assertEquals(.5, tuned.screenAt(tapped.toDouble())!!, 1e-12)
        // No visual mapping discontinuity when zoom crosses 1x with an offset VFO.
        val linear = FrequencyProjection.listeningCentered(100_000_000, 2_000_000, 100_600_000, 1.0)
        val almost =
            FrequencyProjection.listeningCentered(100_000_000, 2_000_000, 100_600_000, 1.000000001)
        for (i in 0..100) assertEquals(
            linear.frequencyAt(i / 100.0),
            almost.frequencyAt(i / 100.0),
            .01,
        )
    }

    @Test
    fun edgeOrTransientOutsideCaptureLeavesUncapturedHalfBlankRatherThanMovingCenter() {
        for (listening in listOf(98_900_000L, 99_000_000L, 101_000_000L, 101_100_000L)) {
            val p = FrequencyProjection.listeningCentered(100_000_000, 2_000_000, listening, 16.0)
            assertEquals(.5, p.screenAt(listening.toDouble())!!, 1e-12)
            assertEquals(p.capture, p.visible.intersect(p.capture))
            assertTrue(p.segments.all { it.rf.widthHz > 0 })
            val bins = PeakBins(FloatArray(2048) { -20f })
            val mapped = ProjectedBinRanges(p, p.capture, 2048, 400)
            if (listening <= p.capture.lowHz) {
                assertTrue((0 until 200).all { !mapped.peakAt(bins, it).isFinite() })
            } else {
                assertTrue((200 until 400).all { !mapped.peakAt(bins, it).isFinite() })
            }
        }
    }

    @Test
    fun sharedVectorAndCollapsedFlanks() {
        val p = FrequencyProjection.focusContext(100_000_000, 2_000_000, 100_000_000.0, 2.0)
        for ((hz, x) in
            listOf(99e6 to 0.0, 99.65e6 to .15, 100e6 to .5, 100.35e6 to .85, 101e6 to 1.0)) {
            assertEquals(x, p.screenAt(hz)!!, 1e-12)
            assertEquals(hz, p.frequencyAt(x), 1e-6)
        }
        val right = FrequencyProjection.focusContext(100_000_000, 2_000_000, 101e6, 2.0)
        assertEquals(.30, right.screenAt(100.3e6)!!, 1e-12)
        assertEquals(1.0, right.screenAt(101e6)!!, 1e-12)
        assertEquals(listOf(PlotRegion.LEFT, PlotRegion.FOCUS), right.segments.map { it.region })
        val left = FrequencyProjection.focusContext(100_000_000, 2_000_000, 99e6, 2.0)
        assertEquals(listOf(PlotRegion.FOCUS, PlotRegion.RIGHT), left.segments.map { it.region })
        assertEquals(.70, left.screenAt(99.7e6)!!, 1e-12)
        assertNull(left.screenAt(98.9e6))
        assertEquals(RfInterval(99e6, 99.1e6), left.visible.intersect(RfInterval(98e6, 99.1e6)))
    }

    @Test
    fun monotonicSeamsAndRoundTrips() {
        for (zoom in listOf(1.0, 1.00001, 1.37, 2.0, 16.0)) {
            for (focus in listOf(98e6, 99.4e6, 100e6, 100.6e6, 102e6)) {
                val p = FrequencyProjection.focusContext(100_000_000, 2_000_000, focus, zoom)
                for ((a, b) in p.segments.zipWithNext()) {
                    assertEquals(a.right, b.left)
                    assertEquals(a.rf.highHz, b.rf.lowHz)
                    assertEquals(PlotRegion.FOCUS, p.regionAt(a.right))
                    assertEquals(a.rf.highHz, p.frequencyAt(a.right), 1e-6)
                }
                for (width in listOf(67.0, 1080.0, 2560.0)) {
                    var prev = Double.NEGATIVE_INFINITY
                    for (i in 0..1000) {
                        val hz = 99e6 + i * 2000.0
                        val x = p.pixelAt(hz, width)!!
                        assertTrue(x > prev)
                        prev = x
                        assertEquals(hz, p.frequencyAtPixel(x, width), 1.0)
                        val rounded = kotlin.math.round(x)
                        val halfPixel =
                            maxOf(
                                abs(p.frequencyAtPixel(x + .5, width) - hz),
                                abs(p.frequencyAtPixel(x - .5, width) - hz),
                            )
                        assertTrue(abs(p.frequencyAtPixel(rounded, width) - hz) <= halfPixel + 1.0)
                    }
                }
            }
        }
    }

    @Test
    fun linearAndNativeBinCenters() {
        val p = FrequencyProjection.focusContext(100_000_000, 2_000_000, 99e6, 1.0)
        assertFalse(p.hasFlanks)
        assertEquals(100e6, p.frequencyAt(.5))
        assertEquals(99e6, fftBinCenterHz(p.capture, 0, 2048))
        assertEquals(100e6, fftBinCenterHz(p.capture, 1024, 2048))
        assertTrue(fftBinCenterHz(p.capture, 2047, 2048) < p.capture.highHz)
        val v = FrequencyViewport(4f, .6f)
        val legacy = FrequencyProjection.linear(100_000_000, 2_000_000, v)
        for (x in listOf(0f, .3f, .5f, 1f)) {
            assertEquals(99e6 + v.frequency(x) * 2e6, legacy.frequencyAt(x.toDouble()), 1.0)
        }
    }
}
