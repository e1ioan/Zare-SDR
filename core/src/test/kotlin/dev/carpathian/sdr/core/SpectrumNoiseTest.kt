package dev.carpathian.sdr.core

import kotlin.math.ln
import kotlin.math.log10
import kotlin.test.*
import org.junit.Test

class SpectrumNoiseTest {
    @Test
    fun medianCorrectionTracksAveragingInsteadOfAssumingOneExponentialFft() {
        assertEquals(ln(2.0), SpectrumNoise.medianPowerRatio(1.0))
        // Independent gamma-distribution median/mean reference values.
        assertEquals(0.839173495, SpectrumNoise.medianPowerRatio(2.0), 0.004)
        assertEquals(0.95865618, SpectrumNoise.medianPowerRatio(8.0), 0.001)
        assertEquals(0.976738, SpectrumNoise.medianPowerRatio(14.26), 0.001)
        assertTrue(SpectrumNoise.medianPowerRatio(31.0) < 1.0)
        for (invalid in listOf(0.0, -1.0, Double.NaN, Double.POSITIVE_INFINITY)) assertFailsWith<
            IllegalArgumentException
        > {
            SpectrumNoise.medianPowerRatio(invalid)
        }
    }

    @Test
    fun averagedNoiseAndChannelPowerProduceTheExpectedSnr() {
        val ratio = SpectrumNoise.medianPowerRatio(14.26)
        val medianDb = (-100.0 + 10 * log10(ratio)).toFloat()
        val receiver = ReceiverSettings(DemodMode.NFM)
        val noiseOnly = FloatArray(2048) { -100f }
        val noise = RfSignalEstimate.measure(noiseOnly, 1024000, 0, receiver, medianDb, ratio)
        assertTrue(noise.snrDb.isNaN() || noise.snrDb < -50f)
        val signalAndNoise = FloatArray(2048) { -90f } // 10x noise = noise + 9x signal
        val signal = RfSignalEstimate.measure(signalAndNoise, 1024000, 0, receiver, medianDb, ratio)
        assertEquals((10 * log10(9.0)).toFloat(), signal.snrDb, 0.001f)
        val wrong = RfSignalEstimate.measure(signalAndNoise, 1024000, 0, receiver, medianDb)
        assertTrue(wrong.snrDb < signal.snrDb - 1f)
        assertTrue(
            RfSignalEstimate.measure(signalAndNoise, 1024000, 0, receiver, medianDb, Double.NaN)
                .powerDbfs
                .isNaN()
        )
    }
}
