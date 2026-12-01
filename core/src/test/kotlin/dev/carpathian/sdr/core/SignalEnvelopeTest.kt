package dev.carpathian.sdr.core

import dev.carpathian.sdr.core.signalid.SignalFeatureMeter
import dev.carpathian.sdr.core.signalid.SignalPlot
import dev.carpathian.sdr.core.signalid.SignalTimeRange
import dev.carpathian.sdr.core.signalid.envelopeDetail
import kotlin.test.*

class SignalEnvelopeTest {
    @Test
    fun narrowObservationRetainsMeasuredPowerOutsideTheAutomaticTile() {
        val meter = SignalFeatureMeter(0.5, 7500.0)
        val iq = FloatArray(64000 * 4)
        for (i in 0 until 64000) {
            iq[4 * i] =
                when (i / 6400) {
                    2 -> .5f
                    7 -> .25f
                    else -> .01f
                }
        }
        meter.push(iq, 64000)
        iq.fill(0f)
        val detail = assertNotNull(meter.finish().envelope)
        assertEquals(64000, detail.values.size)
        assertEquals(-0.5, detail.startMs)
        assertEquals(1.0 / 64, detail.stepMs)
        assertEquals(0f, detail.values[16000], .001f)
        assertEquals(-6.0206f, detail.values[48000], .001f)
        val selected = assertNotNull(detail.envelopeDetail(SignalTimeRange(749.5, 750.5)))
        assertEquals(65, selected.values.size)
        assertEquals(749.5, selected.startMs, 1e-9)
        assertEquals(750.5, selected.endMs, 1e-9)
        assertTrue(selected.values.all { kotlin.math.abs(it + 6.0206f) < .001f })
    }

    @Test
    fun wideObservationRetainsNativeBinsAndTheirTimeGrid() {
        val p = FloatArray(1000) { if (it == 700) 1f else .01f }
        val f =
            SignalFeatureMeter(0.5, 23000.0)
                .wide(p, FloatArray(p.size) { .001f }, p.size, 2.0, 85000.0)
        val envelope = assertNotNull(f.envelope)
        assertEquals(1000, envelope.values.size)
        assertEquals(2.0, envelope.stepMs)
        assertEquals(1399.5, envelope.timeAt(700), 1e-9)
        val selected = assertNotNull(envelope.envelopeDetail(SignalTimeRange(1397.5, 1401.5)))
        assertContentEquals(floatArrayOf(-20f, 0f, -20f), selected.values)
    }

    @Test
    fun selectionMovesWithoutChangingWidthAndResizesWithinBounds() {
        val bounds = SignalTimeRange(10.0, 100.0)
        val selection = SignalTimeRange(30.0, 50.0)
        assertEquals(SignalTimeRange(80.0, 100.0), selection.move(100.0, bounds))
        assertEquals(SignalTimeRange(10.0, 30.0), selection.move(-100.0, bounds))
        assertEquals(SignalTimeRange(10.0, 50.0), selection.resizeStart(-100.0, bounds, 1.0))
        assertEquals(SignalTimeRange(49.0, 50.0), selection.resizeStart(100.0, bounds, 1.0))
        assertEquals(SignalTimeRange(30.0, 100.0), selection.resizeEnd(100.0, bounds, 1.0))
        assertEquals(SignalTimeRange(30.0, 31.0), selection.resizeEnd(-100.0, bounds, 1.0))
    }

    @Test
    fun largeDetailPreservesExtremaAndTheirRealSampleTimes() {
        val values = FloatArray(10000) { -20f }
        values[2451] = -90f
        values[5678] = 0f
        val original = SignalPlot(0.0, .01, values, "dB")
        val detail = assertNotNull(original.envelopeDetail(SignalTimeRange(10.0, 90.0), 64))
        assertTrue(detail.values.size <= 64)
        assertEquals(10.0, detail.startMs, 1e-9)
        assertEquals(90.0, detail.endMs, 1e-9)
        assertEquals(24.51, detail.timeAt(detail.values.indexOfFirst { it == -90f }), 1e-9)
        assertEquals(56.78, detail.timeAt(detail.values.indexOfFirst { it == 0f }), 1e-9)
        assertNull(original.envelopeDetail(SignalTimeRange(101.0, 102.0)))
        assertNull(SignalFeatureMeter(0.0, 7500.0).finish().envelope)
    }
}
