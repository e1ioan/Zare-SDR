package dev.carpathian.sdr.core

import kotlin.test.*
import org.junit.Test

class DisplayLevelsTest {
    @Test
    fun medianRejectsStrongSparsePeaksAndScaleUsesFortyFiveDb() {
        val bins = FloatArray(101) { -90f }
        bins[10] = -10f
        bins[50] = Float.NaN
        val result = AutoDisplayLevels().process(bins, 0, 100)
        assertEquals(-90f, result.noiseDb)
        assertEquals(-93f, result.floorDb)
        assertEquals(-48f, result.topDb)
    }

    @Test
    fun levelChangesAreSlowGlobalAndResetAtRetuneOrGap() {
        val auto = AutoDisplayLevels()
        auto.process(FloatArray(32) { -100f }, 0, 100)
        val next = auto.process(FloatArray(32) { -60f }, 50_000_000, 100)
        assertTrue(next.noiseDb in -100f..-99.95f)
        assertEquals(-103f, next.floorDb)
        assertEquals(-63f, auto.process(FloatArray(32) { -60f }, 100_000_000, 200).floorDb)
        assertEquals(-93f, auto.process(FloatArray(32) { -90f }, 900_000_000, 200).floorDb)
    }

    @Test
    fun invalidBinsAreNotTreatedAsNoiseOrSignal() {
        val result = AutoDisplayLevels().process(floatArrayOf(Float.NaN), 0, 100)
        assertTrue(result.noiseDb.isNaN())
        assertTrue(result.floorDb.isFinite())
        assertTrue(
            RfSignalEstimate.measure(floatArrayOf(Float.NaN), 1024000, 0, ReceiverSettings(), -90f)
                .powerDbfs
                .isNaN()
        )
    }

    @Test
    fun paletteKeepsNoiseDarkAndGivesStrongSignalsWarmColors() {
        val noise = WaterfallHistory.color(-90f, -93f, 45f)
        val cyan = WaterfallHistory.color(-77.25f, -93f, 45f)
        val red = WaterfallHistory.color(-48f, -93f, 45f)
        assertTrue((noise and 255) < 32)
        assertTrue(((noise ushr 8) and 255) < 32)
        assertTrue(((cyan ushr 8) and 255) > 180)
        assertTrue((cyan and 255) > 180)
        assertTrue(((red ushr 16) and 255) > 200)
        assertTrue(((red ushr 8) and 255) < 100)
    }

    @Test
    fun equalSamplesInDifferentRowsHaveIdenticalColorsWithoutRowNormalization() {
        val h = WaterfallHistory(2, 2, 100)
        h.append(floatArrayOf(-80f, -100f), 0)
        h.append(floatArrayOf(-80f, -30f), 100)
        val pixels = IntArray(4)
        h.pixels(-93f, pixels, 45f)
        assertEquals(pixels[0], pixels[2])
        assertNotEquals(pixels[1], pixels[3])
    }

    @Test
    fun channelPowerSumsBandBinsAndSnrSubtractsNoiseBeforeTakingRatio() {
        val bins = FloatArray(2048) { -100f }
        val receiver = ReceiverSettings(DemodMode.NFM)
        val noise = RfSignalEstimate.measure(bins, 1024000, 0, receiver, -100f)
        assertTrue(noise.snrDb.isNaN())
        bins[1024] = -40f
        val signal = RfSignalEstimate.measure(bins, 1024000, 0, receiver, -100f)
        assertTrue(signal.powerDbfs in -42f..-40f)
        assertTrue(signal.snrDb > 40)
        val elsewhere = RfSignalEstimate.measure(bins, 1024000, 300000, receiver, -100f)
        assertTrue(elsewhere.snrDb.isNaN())
    }

    @Test
    fun pmrTapGridUsesOffsetAndTrackingBypassesAllSnapping() {
        assertEquals(446081250L, TuningGrid.snap(446082929, 100000, DemodMode.NFM))
        assertEquals(446006250L, TuningGrid.snap(446000000, 12500, DemodMode.NFM))
        assertEquals(446193750L, TuningGrid.snap(446200000, 12500, DemodMode.NFM))
        assertEquals(446082929L, TuningGrid.snap(446082929, 12500, DemodMode.NFM, true))
        assertEquals(97400000L, TuningGrid.snap(97412345, 100000, DemodMode.WFM))
        val ticks = SpectrumGuide.ticks(446000000.0, 446100000.0, 12500, 10, 6250)
        assertTrue(ticks.all { (it - 446006250) % 12500 == 0L })
    }

    @Test
    fun placeValueSwipesDoNotLoseHzPrecision() {
        assertEquals(1000000L, TuningGrid.digitDelta(1000000, 1))
        assertEquals(-2L, TuningGrid.digitDelta(1, -2))
        assertEquals(12000L, TuningGrid.digitDelta(1000, 12))
    }
}
