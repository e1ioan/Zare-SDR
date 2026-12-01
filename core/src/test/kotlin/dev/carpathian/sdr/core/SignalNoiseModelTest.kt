package dev.carpathian.sdr.core

import dev.carpathian.sdr.core.signalid.*
import kotlin.test.*

class SignalNoiseModelTest {
    private fun bursts(model: SignalNoiseModel, leaked: Boolean): SignalFeatures {
        val meter = SignalFeatureMeter(0.0, 3000.0, noiseModel = model)
        val input = FloatArray(64000 * 4)
        for (i in 0 until 64000) {
            val active = (i / 64) in 200 until 250 || (i / 64) in 600 until 650
            val amplitude = if (active) .011f else .006f
            input[4 * i] = amplitude
            input[4 * i + 2] = amplitude
            // Aligned broad IQ carries the selected signal plus a guard component.
            input[4 * i + 3] = if (active && leaked) .08f else .015f
        }
        meter.push(input, 64000)
        return meter.finish()
    }

    @Test
    fun calibratedNarrowChannelRecoversBurstsRejectedByOldFixedScale() {
        val calibrated = bursts(SignalNoiseModel(.148, 18620.0), leaked = false)
        assertEquals(2, calibrated.count)
        assertEquals(50.0, assertNotNull(calibrated.widthMs), 1.0)
        assertEquals(0, bursts(SignalNoiseModel(.48, 18620.0), leaked = false).count)
        val iq = assertNotNull(calibrated.analysisIq)
        val detail = iq.inspect(SignalTimeRange(210.0, 240.0), false)
        assertNotNull(detail.frequency)
        assertNull(iq.inspect(SignalTimeRange(320.0, 350.0), false).frequency)
    }

    @Test
    fun contaminatedSmallGuardUsesQuietPercentileForBurstsAndFrequencyMask() {
        val model = SignalNoiseModel(10.6, 1739.0)
        val result = bursts(model, leaked = true)
        assertEquals(2, result.count)
        assertEquals(50.0, assertNotNull(result.widthMs), 1.0)
        val iq = assertNotNull(result.analysisIq)
        assertNotNull(iq.inspect(SignalTimeRange(210.0, 240.0), false).frequency)
        assertNull(iq.inspect(SignalTimeRange(320.0, 350.0), false).frequency)
        // A quiet residual is still useful evidence when the whole selected channel is active.
        assertEquals(.001, model.resolvedFloor(.1, .001), 1e-9)
        assertEquals(.01, model.resolvedFloor(.01, .1), 1e-9)
        assertEquals(.1, SignalNoiseModel(.148, 18620.0).resolvedFloor(.01, .1), 1e-9)
    }
}
