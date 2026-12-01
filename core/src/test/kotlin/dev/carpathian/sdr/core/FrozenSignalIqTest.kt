package dev.carpathian.sdr.core

import dev.carpathian.sdr.core.signalid.*
import kotlin.math.*
import kotlin.test.*

class FrozenSignalIqTest {
    @Test
    fun constantEnvelopeTwoTonesFollowSelectedRangeAfterCaptureRetired() {
        val meter = SignalFeatureMeter(.5, 7500.0)
        val input = FloatArray(64000 * 4)
        var phase = 0.0
        for (i in 0 until 64000) {
            val hz = if (i < 32000) -2000.0 else 3000.0
            val amplitude = if (i in 16000 until 22000) 0.0 else .5
            phase += 2 * PI * hz / 64000
            input[4 * i] = (amplitude * cos(phase)).toFloat()
            input[4 * i + 1] = (amplitude * sin(phase)).toFloat()
            input[4 * i + 2] = input[4 * i]
            input[4 * i + 3] = input[4 * i + 1]
        }
        meter.push(input, 64000)
        input.fill(0f) // no borrowed input or pool storage retained
        val iq = assertNotNull(meter.finish().analysisIq)
        val first = iq.inspect(SignalTimeRange(100.0, 110.0))
        val second = iq.inspect(SignalTimeRange(700.0, 710.0))
        val a = assertNotNull(first.frequency)
        val b = assertNotNull(second.frequency)
        assertEquals(1.0 / 64, a.stepMs)
        assertTrue(a.startMs >= 100 && a.endMs <= 110)
        assertTrue(a.values.filter { it.isFinite() }.all { abs(it + 2f) < .001 })
        assertTrue(b.values.filter { it.isFinite() }.all { abs(it - 3f) < .001 })
        assertTrue(assertNotNull(second.amplitudeVariation) < .001)
        val h = assertNotNull(second.histogram)
        assertEquals(
            3000.0,
            h.firstHz + (h.counts.indices.maxBy { h.counts[it] } + .5) * h.stepHz,
            h.stepHz,
        )
        val quiet = iq.inspect(SignalTimeRange(260.0, 310.0))
        assertNull(quiet.frequency)
        assertNull(quiet.histogram)
        assertNull(quiet.amplitudeVariation)
    }

    @Test
    fun spectrogramUsesActualWindowClockAndPositiveFrequencyOrientation() {
        val count = 2048
        val samples = FloatArray(count * 2)
        for (i in 0 until count) {
            val phase = 2 * PI * 3000 * i / 64000
            samples[2 * i] = cos(phase).toFloat()
            samples[2 * i + 1] = sin(phase).toFloat()
        }
        val iq = FrozenSignalIq(samples, count, 10.0, 7500.0, 0.0)
        val range = SignalTimeRange(12.0, 30.0)
        val s = assertNotNull(iq.inspect(range).spectrogram)
        assertTrue(s.centersMs.all { it in range.startMs..range.endMs })
        assertTrue(s.centersMs.size <= 160)
        val peak = (0 until s.bins).maxBy { s.relativeDb[it] }
        assertEquals(3000.0, s.firstHz + peak * s.stepHz, s.stepHz)
        assertEquals(0f, s.relativeDb.max(), .01f)
        assertNull(iq.inspect(range, includeSpectrogram = false).spectrogram)
        assertNull(iq.inspect(SignalTimeRange(100.0, 110.0)).frequency)
    }

    @Test
    fun robustScaleDownweightsIsolatedEdgesAndKeepsLinearReference() {
        val samples = FloatArray(1000) { -8f + (it % 10) / 2f }
        for (i in 0 until 40) samples[i] = -90f
        for (i in 960 until 1000) samples[i] = 0f
        val p = SignalPlot(0.0, .01, samples, "dB")
        val range = SignalTimeRange(0.0, 9.99)
        val (lo, hi) = assertNotNull(p.robustLimits(range, linear = false))
        assertTrue(lo > -10 && hi < 0)
        val linear = assertNotNull(p.robustLimits(range, linear = true))
        assertEquals(10.0.pow(lo / 10.0), linear.first.toDouble(), 1e-6)
        assertEquals(1f, p.linearPower().values.last(), 1e-6f)
        assertEquals(p.endMs, p.linearPower().endMs)
    }

    @Test
    fun maskedFrequencyDecimationNeverBridgesAnInvalidInterval() {
        val values = FloatArray(10000) { if (it in 3000..6999) Float.NaN else 2f }
        val plot = SignalPlot(0.0, .01, values, "kHz")
        val detail = assertNotNull(plot.envelopeDetail(SignalTimeRange(0.0, 99.99), 64))
        assertTrue(detail.values.size <= 64)
        assertTrue(detail.values.any { it.isNaN() })
        assertTrue(detail.values.any { it == 2f })
        assertEquals(99.99, detail.endMs, 1e-9)
    }

    @Test
    fun phaseProductSmoothingReducesJitterAndDoesNotCrossQuietSamples() {
        val count = 640
        val random = java.util.Random(1301)
        val samples = FloatArray(count * 2)
        val phase = DoubleArray(count) { 2 * PI * 2200 * it / 64000 + .08 * random.nextGaussian() }
        for (i in 0 until count) {
            if (i in 240..299) continue
            samples[2 * i] = cos(phase[i]).toFloat()
            samples[2 * i + 1] = sin(phase[i]).toFloat()
        }
        val iq = FrozenSignalIq(samples, count, 0.0, 7500.0, .001)
        val plot = assertNotNull(iq.inspect(SignalTimeRange(0.0, 9.99)).frequency)
        val finite = plot.values.filter { it.isFinite() }
        assertTrue(finite.size > 500)
        val rawRms =
            sqrt(
                (1 until 240)
                    .map { (phase[it] - phase[it - 1]) * 64 / (2 * PI) - 2.2 }
                    .map { it * it }
                    .average()
            )
        val smoothRms = sqrt(finite.map { (it - 2.2) * (it - 2.2) }.average())
        assertTrue(smoothRms < rawRms * .5)
        for (i in plot.values.indices) {
            val tick = plot.timeAt(i) * 64
            // No five-product window can be centered within 2.5 samples of this gap.
            if (tick > 236.5 && tick < 302.5) assertTrue(plot.values[i].isNaN())
        }
    }

    @Test
    fun wideResultsNeverPretendToRetainWidebandIq() {
        val p = FloatArray(100) { .25f }
        val meter = SignalFeatureMeter(0.0, 23000.0, retainComplex = false)
        meter.push(FloatArray(640 * 4) { .05f }, 640)
        assertNull(meter.wide(p, p, p.size, 1.0, 90000.0).analysisIq)
    }
}
