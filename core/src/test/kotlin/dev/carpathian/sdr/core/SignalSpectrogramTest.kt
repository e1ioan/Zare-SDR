package dev.carpathian.sdr.core

import dev.carpathian.sdr.core.signalid.*
import kotlin.math.*
import kotlin.test.*

class SignalSpectrogramTest {
    private fun signal(
        count: Int,
        startMs: Double = 0.0,
        noisePower: Double = .001,
        amplitude: (Int) -> Double = { .7 },
        frequency: (Int) -> Double = { 1100.0 },
    ): FrozenSignalIq {
        val iq = FloatArray(2 * count)
        var phase = 0.0
        for (j in 0 until count) {
            phase += 2 * PI * frequency(j) / 64000
            iq[2 * j] = (amplitude(j) * cos(phase)).toFloat()
            iq[2 * j + 1] = (amplitude(j) * sin(phase)).toFloat()
        }
        return FrozenSignalIq(iq, count, startMs, 7500.0, noisePower)
    }

    private fun tone(j: Int, hz: Double) = sin(2 * PI * hz * j / 64000)

    private fun peakHz(s: BurstSpectrogram, row: Int): Double {
        val bin = (0 until s.bins).maxBy { s.relativeDb[row * s.bins + it] }
        return s.firstHz + bin * s.stepHz
    }

    @Test
    fun fmAudioRecoversChangingTonesFromOffsetCarrierAndPreservesTime() {
        val iq =
            signal(16000, startMs = 10.0) { j ->
                1700 + 1800 * tone(j, if (j < 8000) 750.0 else 2187.5)
            }
        val range = SignalTimeRange(26.0, 234.0)
        val detail = iq.inspect(range, false)
        assertEquals(SpectrogramView.FM_AUDIO, defaultSpectrogramView(detail, false))
        assertEquals(SpectrogramView.RF, defaultSpectrogramView(detail, true))
        val s = assertNotNull(iq.spectrogram(range, SpectrogramView.FM_AUDIO))
        assertEquals(16.0, s.windowMs)
        assertEquals(62.5, s.stepHz)
        assertEquals(0.0, s.firstHz)
        assertEquals(52, s.bins)
        assertEquals(34.0, s.centersMs.first(), .02)
        assertEquals(226.0, s.centersMs.last(), .02)
        assertTrue((1 until s.centersMs.size).all { s.centersMs[it] - s.centersMs[it - 1] <= 8.02 })
        for (row in s.centersMs.indices) {
            val t = s.centersMs[row]
            if (t < 125) assertEquals(750.0, peakHz(s, row), s.stepHz)
            if (t > 145) assertEquals(2187.5, peakHz(s, row), s.stepHz)
        }
        assertEquals(0f, s.relativeDb.max(), .001f)
        assertNull(iq.spectrogram(SignalTimeRange(26.0, 35.0), SpectrogramView.FM_AUDIO))
    }

    @Test
    fun amAudioRecoversEnvelopeToneAndAutoPrefersAmForSteadyCarrier() {
        val iq =
            signal(12000, amplitude = { j -> .6 + .35 * tone(j, 1125.0) }, frequency = { 1400.0 })
        val range = SignalTimeRange(20.0, 160.0)
        val detail = iq.inspect(range, false)
        assertEquals(SpectrogramView.AM_AUDIO, defaultSpectrogramView(detail, false))
        val s = assertNotNull(iq.spectrogram(range, SpectrogramView.AM_AUDIO))
        assertTrue(s.centersMs.indices.all { abs(peakHz(s, it) - 1125.0) <= s.stepHz })
        assertEquals(20.0 + 1023 / 128.0, s.centersMs.first(), 1e-9)
        assertTrue(s.relativeDb[0] < -50f)
    }

    @Test
    fun quietFmPairsStaySilentAndLongSelectionsAreBounded() {
        val iq =
            signal(
                320000,
                amplitude = { if (it in 64000..128000) .0 else .7 },
                frequency = { 1800 + 1100 * tone(it, 1000.0) },
            )
        val range = SignalTimeRange(0.0, 4999.0)
        val detail = iq.inspect(range, false)
        assertNull(detail.amplitudeVariation)
        assertEquals(SpectrogramView.RF, defaultSpectrogramView(detail, false))
        val s = assertNotNull(iq.spectrogram(range, SpectrogramView.FM_AUDIO))
        assertEquals(320, s.centersMs.size)
        val quietRows = s.centersMs.indices.filter { s.centersMs[it] in 1010.0..1990.0 }
        assertTrue(quietRows.isNotEmpty())
        for (row in quietRows) {
            assertTrue((0 until s.bins).all { s.relativeDb[row * s.bins + it] == -80f })
        }
        val quiet =
            assertNotNull(iq.spectrogram(SignalTimeRange(1100.0, 1200.0), SpectrogramView.FM_AUDIO))
        assertTrue(quiet.relativeDb.all { it == -80f })
    }

    @Test
    fun rfViewIsIdenticalToExistingPathAndAutoHasConservativeFallbacks() {
        val iq = signal(8000, frequency = { -3200.0 })
        val range = SignalTimeRange(0.0, 100.0)
        val original = assertNotNull(iq.inspect(range).spectrogram)
        val rf = assertNotNull(iq.spectrogram(range, SpectrogramView.RF))
        assertContentEquals(original.centersMs, rf.centersMs)
        assertContentEquals(original.relativeDb, rf.relativeDb)
        assertEquals(original.firstHz, rf.firstHz)
        val narrow = FrequencyHistogram(-500.0, 100.0, intArrayOf(10, 0, 40, 40, 0, 10))
        assertEquals(200.0, narrow.centralWidthHz())
        val spread = FrequencyHistogram(-500.0, 100.0, IntArray(10) { 10 })
        assertEquals(800.0, spread.centralWidthHz())
        val empty = FrequencyHistogram(0.0, 100.0, IntArray(8))
        assertEquals(Double.POSITIVE_INFINITY, empty.centralWidthHz())
        fun mode(v: Double?, h: FrequencyHistogram?, fskLike: Boolean = false) =
            defaultSpectrogramView(FrozenSignalDetail(null, h, null, v), fskLike)
        assertEquals(SpectrogramView.RF, mode(.01, narrow, true))
        assertEquals(SpectrogramView.FM_AUDIO, mode(.099, null))
        assertEquals(SpectrogramView.RF, mode(.10, narrow))
        assertEquals(SpectrogramView.RF, mode(.249, narrow))
        assertEquals(SpectrogramView.AM_AUDIO, mode(.25, narrow))
        assertEquals(SpectrogramView.RF, mode(.7, spread))
        assertEquals(SpectrogramView.RF, mode(.7, empty))
        assertEquals(SpectrogramView.RF, mode(.7, null))
        assertEquals(SpectrogramView.RF, mode(null, narrow))
    }
}
