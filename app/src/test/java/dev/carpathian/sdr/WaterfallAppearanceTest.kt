package dev.carpathian.sdr

import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.MotionEvent
import dev.carpathian.sdr.core.FrequencyProjection
import dev.carpathian.sdr.core.FrequencyViewport
import dev.carpathian.sdr.core.SignalPeakFrame
import dev.carpathian.sdr.core.WaterfallHistory
import dev.carpathian.sdr.core.WaterfallPalette
import dev.carpathian.sdr.core.WaterfallSpan
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class WaterfallAppearanceTest {
    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun flankTapUsesRenderedHistoricalRowRatherThanAdvancingHistoryOrLiveSpectrum() {
        val center = 100_000_000L
        val rate = 2_048_000
        val p = FrequencyProjection.listeningCentered(center, rate, center, 2.0)
        val h = WaterfallHistory(rows = 192)
        val oldSpan = WaterfallSpan(center - 200_000, 1_024_000)
        h.append(FloatArray(2048) { if (it == 256) -30f else -100f }, 0, oldSpan)
        val peak = oldSpan.capture.lowHz + 256 * 500.0
        val x = p.pixelAt(peak, 400.0)!!.toFloat() + 3f
        val view = WaterfallView(RuntimeEnvironment.getApplication())
        view.layout(0, 0, 400, 320)
        val image = Bitmap.createBitmap(400, 320, Bitmap.Config.ARGB_8888)
        val tuned = mutableListOf<Pair<Double, Boolean>>()
        // A live frame must never replace a missing or historical row during the lookup.
        view.focusActions = FocusGraphActions(
            p, { _, _, _ -> }, { fail("Double tap") }, dragHz = {}, pinch = {},
            signalSnap = FlankSignalSnap(SignalPeakFrame(p.capture, FloatArray(2048) { if (it == 440) -20f else -100f }), 1L..Long.MAX_VALUE),
            tuneFlank = { hz, snapped -> tuned.add(hz to snapped) },
        )
        fun redraw() {
            view.update(h, -110f, h.version, FrequencyViewport(2f), .5f, false,
                100f, 12500, 0, rate, centerHz = center, listeningHz = center, projection = p)
            view.draw(Canvas(image))
        }
        fun event(t: Long, delay: Long, action: Int, y: Float) {
            val e = MotionEvent.obtain(t, t + delay, action, x, y, 0)
            view.onTouchEvent(e)
            e.recycle()
        }
        redraw()
        h.separator()
        h.append(FloatArray(2048) { -100f }, h.rowNanos, WaterfallSpan(center, rate))
        val t = android.os.SystemClock.uptimeMillis()
        event(t, 0, MotionEvent.ACTION_DOWN, 1f) // still looking at the old rendered top row
        redraw() // incoming rows scroll before single-tap confirmation
        event(t, 30, MotionEvent.ACTION_UP, 1f)
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(400))
        assertEquals(peak to true, tuned.single())
        event(t + 600, 0, MotionEvent.ACTION_DOWN, 3f) // row 1 is the separator
        event(t + 600, 30, MotionEvent.ACTION_UP, 3f)
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(400))
        assertEquals(p.frequencyAtPixel(x.toDouble(), 400.0) to false, tuned.last())
        assertEquals(2, tuned.size)
    }

    private fun bitmap(view: WaterfallView) =
        WaterfallView::class.java.getDeclaredField("bitmap").let {
            it.isAccessible = true
            it.get(view) as Bitmap
        }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun projectedHistoryKeepsTunedMarkerCenteredAcrossNcoChangesSplitAndPalette() {
        val span = WaterfallSpan(100_000_000, 8_192_000)
        val history = WaterfallHistory(rows = 192)
        history.append(FloatArray(2048) { -60f }, 0, span)
        val view = WaterfallView(RuntimeEnvironment.getApplication())
        view.layout(0, 0, 400, 320)
        val image = Bitmap.createBitmap(400, 320, Bitmap.Config.ARGB_8888)
        var listeningHz = 99_000_000L
        fun show(fraction: Float, palette: WaterfallPalette, black: Boolean = false) {
            val projection =
                FrequencyProjection.listeningCentered(span.centerHz, span.rate, listeningHz, 2.0)
            view.update(
                history,
                -100f,
                history.version,
                FrequencyViewport(2f),
                .5f,
                false,
                70f,
                0,
                0,
                span.rate,
                palette,
                black,
                fraction,
                centerHz = span.centerHz,
                listeningHz = listeningHz,
                projection = projection,
            )
            view.draw(Canvas(image))
        }
        show(.66f, WaterfallPalette.ORIGINAL)
        val old = bitmap(view)
        assertEquals(400, old.width)
        assertEquals(192, old.height)
        assertTrue((199..201).any { image.getPixel(it, 100) == 0xffdbb36b.toInt() })
        val version = history.version
        listeningHz = 101_500_000L
        show(.66f, WaterfallPalette.ORIGINAL)
        assertTrue((199..201).any { image.getPixel(it, 100) == 0xffdbb36b.toInt() })
        assertSame(old, bitmap(view))
        val before = old.getPixel(250, 0)
        show(.45f, WaterfallPalette.COOL_BLUE, true)
        assertSame(old, bitmap(view))
        assertNotEquals(before, old.getPixel(250, 0))
        assertEquals(version, history.version)
        assertEquals(-60f, history.levelAt(listeningHz.toDouble(), 0f), 0f)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun centeredNfmFilterDoesNotChangeWidthOrBecomeAsymmetricWhenTuning() {
        val span = WaterfallSpan(437_138_000, 2_048_000)
        val history = WaterfallHistory(rows = 192)
        history.append(FloatArray(2048) { -60f }, 0, span)
        val view = WaterfallView(RuntimeEnvironment.getApplication())
        val width = 800
        view.layout(0, 0, width, 320)
        val image = Bitmap.createBitmap(width, 320, Bitmap.Config.ARGB_8888)
        val halfWidth = 6250 * 15.0 / span.rate * width
        var previousWidth: Int? = null
        for (listening in listOf(span.centerHz - 487_000, span.centerHz, span.centerHz + 487_000)) {
            val p = FrequencyProjection.listeningCentered(span.centerHz, span.rate, listening, 15.0)
            view.update(
                history,
                -100f,
                history.version,
                FrequencyViewport(15f),
                .5f,
                false,
                70f,
                12500,
                0,
                span.rate,
                centerHz = span.centerHz,
                listeningHz = listening,
                projection = p,
            )
            view.draw(Canvas(image))
            val mid = width / 2
            val bg = image.getPixel(mid - 80, 100)
            val filter = (mid - 80..mid + 80).filter { image.getPixel(it, 100) != bg }
            assertTrue(filter.contains(mid))
            assertTrue(kotlin.math.abs((mid - filter.first()) - halfWidth) <= 1.0)
            assertTrue(kotlin.math.abs((filter.last() - mid) - halfWidth) <= 1.0)
            if (previousWidth != null) assertEquals(previousWidth, filter.size)
            previousWidth = filter.size
        }
    }

    @Test
    fun confirmedFocusTapInspectsTheOriginalHistoricalRow() {
        val span = WaterfallSpan(100_000_000, 2_000_000)
        val history = WaterfallHistory(rows = 192)
        history.append(FloatArray(2048) { -30f }, 0, span)
        val view = WaterfallView(RuntimeEnvironment.getApplication())
        view.layout(0, 0, 400, 200)
        val p = FrequencyProjection.listeningCentered(span.centerHz, span.rate, span.centerHz, 2.0)
        view.update(
            history,
            -100f,
            history.version,
            FrequencyViewport(2f),
            .5f,
            false,
            70f,
            0,
            0,
            span.rate,
            centerHz = span.centerHz,
            projection = p,
        )
        val read = mutableListOf<Pair<Double, Float>>()
        val tuned = mutableListOf<Double>()
        view.onInspectAbsolute = { hz, db -> read.add(hz to db) }
        view.focusActions =
            FocusGraphActions(
                p,
                { _, _, _ -> fail("Spectrum inspection used") },
                { tuned.add(it) },
                dragHz = { fail("Dragged") },
                pinch = { fail("Pinched") },
            )
        val t = android.os.SystemClock.uptimeMillis()
        for ((offset, action) in
            listOf(0L to MotionEvent.ACTION_DOWN, 30L to MotionEvent.ACTION_UP)) {
            val e = MotionEvent.obtain(t, t + offset, action, 200f, .1f, 0)
            view.onTouchEvent(e)
            e.recycle()
        }
        history.append(FloatArray(2048) { -70f }, history.rowNanos, span)
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(400))
        assertEquals(listOf(span.centerHz.toDouble() to -30f), read)
        assertTrue(tuned.isEmpty())
        // A single tap on either compressed side is frequency tuning, not inspection/panning.
        val flankTime = t + 600
        for ((offset, action) in
            listOf(0L to MotionEvent.ACTION_DOWN, 30L to MotionEvent.ACTION_UP)) {
            val e = MotionEvent.obtain(flankTime, flankTime + offset, action, 380f, .1f, 0)
            view.onTouchEvent(e)
            e.recycle()
        }
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(400))
        assertEquals(p.frequencyAt(.95), tuned.single(), 1.0)
        assertEquals(1, read.size)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun renderedHistoryMovesWithTuningIncludingAcrossHardwareRetunes() {
        val span = WaterfallSpan(100_000_000, 1_024_000)
        val shifted = span.copy(centerHz = span.centerHz + 256_000)
        val history = WaterfallHistory(4, 160)
        history.append(floatArrayOf(-100f, -100f, -10f, -100f), 0, span)
        val view = WaterfallView(RuntimeEnvironment.getApplication())
        view.layout(0, 0, 400, 320)
        val rendered = Bitmap.createBitmap(400, 320, Bitmap.Config.ARGB_8888)
        fun show(rf: WaterfallSpan, viewport: FrequencyViewport) {
            view.update(
                history,
                -100f,
                history.version,
                viewport,
                viewport.center,
                false,
                45f,
                0,
                0,
                rf.rate,
                centerHz = rf.centerHz,
            )
            view.draw(Canvas(rendered))
        }
        show(span, FrequencyViewport())
        val peak = rendered.getPixel(250, 1)
        assertEquals(WaterfallHistory.color(-10f, -100f), peak)
        val storedBitmap = bitmap(view)
        val version = history.version
        show(span, FrequencyViewport(2f, .75f))
        assertEquals(peak, rendered.getPixel(100, 1))
        assertNotEquals(peak, rendered.getPixel(250, 1))
        assertSame(storedBitmap, bitmap(view))
        assertEquals(version, history.version)

        history.separator()
        history.append(floatArrayOf(-100f, -10f, -100f, -100f), history.rowNanos, shifted)
        show(shifted, FrequencyViewport())
        assertEquals(peak, rendered.getPixel(150, 1))
        assertEquals(peak, rendered.getPixel(150, 5))
        assertEquals(WaterfallPalette.ORIGINAL.emptyColor, rendered.getPixel(350, 5))
        show(span, FrequencyViewport())
        assertEquals(peak, rendered.getPixel(250, 5))
    }

    @Test
    fun stoppedWaterfallRecolorsWithoutNewFramesOrBitmapAllocation() {
        val history = WaterfallHistory(2, 3)
        history.append(floatArrayOf(-70f, -50f), 0)
        val originalVersion = history.version
        val view = WaterfallView(RuntimeEnvironment.getApplication())
        fun show(palette: WaterfallPalette) =
            view.update(
                history,
                -100f,
                history.version,
                FrequencyViewport(),
                .5f,
                false,
                90f,
                12500,
                0,
                1024000,
                palette,
                true,
            )
        show(WaterfallPalette.COOL_BLUE)
        val originalBitmap = bitmap(view)
        val before = originalBitmap.getPixel(0, 0)
        show(WaterfallPalette.AMBER)
        assertSame(originalBitmap, bitmap(view))
        assertNotEquals(before, originalBitmap.getPixel(0, 0))
        assertEquals(originalVersion, history.version)
        assertEquals(-70f, history.levelAt(0f, 0f), 0f)
    }

    @Test
    fun switchingThemeRefreshesGapPixelsAtTheSameFrameVersion() {
        val history = WaterfallHistory(1, 2)
        val view = WaterfallView(RuntimeEnvironment.getApplication())
        fun show(black: Boolean) =
            view.update(
                history,
                -100f,
                history.version,
                FrequencyViewport(),
                .5f,
                false,
                45f,
                12500,
                0,
                1024000,
                WaterfallPalette.ORIGINAL,
                black,
            )
        show(false)
        assertEquals(WaterfallPalette.ORIGINAL.emptyColor, bitmap(view).getPixel(0, 0))
        show(true)
        assertEquals(0xff000000.toInt(), bitmap(view).getPixel(0, 0))
        show(false)
        assertEquals(WaterfallPalette.ORIGINAL.emptyColor, bitmap(view).getPixel(0, 0))
    }
}
