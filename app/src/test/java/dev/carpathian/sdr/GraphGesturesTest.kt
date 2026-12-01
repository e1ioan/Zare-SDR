package dev.carpathian.sdr

import android.os.Looper
import android.view.MotionEvent
import dev.carpathian.sdr.core.FrequencyProjection
import dev.carpathian.sdr.core.SignalPeakFrame
import java.time.Duration
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class GraphGesturesTest {
    @Test
    fun bubbleActionUsesPointerDownIdentityAndRequiresAnUnlockedSingleTap() {
        var marker = "first"
        var locked = false
        var inspected = 0
        var held = 0
        val recalled = mutableListOf<String>()
        val gestures =
            GraphGestures(
                RuntimeEnvironment.getApplication(),
                { locked },
                { 400 },
                {},
                { _, _ -> inspected++ },
                {},
                { _, _ -> },
                menu = { held++ },
                tapActionAtDown = { event ->
                    val id = marker
                    if (event.y < 30f) ({ recalled.add(id) }) else null
                },
            )
        val looper = shadowOf(Looper.getMainLooper())
        fun touch(downTime: Long, action: Int, y: Float) {
            val event =
                MotionEvent.obtain(
                    downTime,
                    android.os.SystemClock.uptimeMillis(),
                    action,
                    80f,
                    y,
                    0,
                )
            gestures.touch(event)
            event.recycle()
        }
        fun tap(y: Float) {
            val time = android.os.SystemClock.uptimeMillis()
            touch(time, MotionEvent.ACTION_DOWN, y)
            touch(time, MotionEvent.ACTION_UP, y)
        }
        fun confirm() = looper.idleFor(Duration.ofMillis(400))

        tap(20f)
        marker = "second"
        assertTrue(recalled.isEmpty())
        confirm()
        assertEquals(listOf("first"), recalled)
        assertEquals(0, inspected)

        tap(80f)
        confirm()
        assertEquals(1, inspected)

        tap(20f)
        locked = true
        confirm()
        locked = false
        assertEquals(listOf("first"), recalled)

        val time = android.os.SystemClock.uptimeMillis()
        touch(time, MotionEvent.ACTION_DOWN, 20f)
        looper.idleFor(Duration.ofSeconds(1))
        touch(time, MotionEvent.ACTION_UP, 20f)
        assertEquals(1, held)
        assertEquals(listOf("first"), recalled)
    }

    @Test
    fun onlyConfirmedFlankSingleTapSnapsAndLockStillBlocksIt() {
        val context = RuntimeEnvironment.getApplication()
        val p = FrequencyProjection.listeningCentered(100_000_000, 2_048_000, 100_000_000, 2.0)
        val peak = 99_357_000.0
        val frame = SignalPeakFrame(p.capture, FloatArray(2048) { if (it == 381) -30f else -100f })
        val x = p.pixelAt(peak, 400.0)!!.toFloat() + 3f
        var locked = false
        var inspected = 0
        val flank = mutableListOf<Pair<Double, Boolean>>()
        val normal = mutableListOf<Double>()
        val gestures = GraphGestures(
            context, { locked }, { 400 }, {}, { _, _ -> fail("Legacy inspect") },
            { fail("Legacy tune") }, { _, _ -> fail("Unexpected drag") },
            focus = {
                FocusGraphActions(p, { _, _, _ -> inspected++ }, { normal.add(it) },
                    dragHz = {}, pinch = {}, signalSnap = FlankSignalSnap(frame, 1L..Long.MAX_VALUE),
                    tuneFlank = { hz, snapped -> flank.add(hz to snapped) })
            },
        )
        fun tap(t: Long, at: Float) {
            for ((action, delay) in listOf(MotionEvent.ACTION_DOWN to 0L, MotionEvent.ACTION_UP to 30L)) {
                val e = MotionEvent.obtain(t, t + delay, action, at, 50f, 0)
                gestures.touch(e)
                e.recycle()
            }
        }
        fun confirmed() = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(400))
        val t = android.os.SystemClock.uptimeMillis()
        tap(t, x)
        assertTrue(flank.isEmpty())
        confirmed()
        assertEquals(peak to true, flank.single())
        tap(t + 600, x)
        tap(t + 720, x)
        confirmed()
        assertEquals(1, flank.size)
        assertEquals(p.frequencyAtPixel(x.toDouble(), 400.0), normal.single(), 1e-6)
        tap(t + 1400, 200f)
        confirmed()
        assertEquals(1, inspected)
        locked = true
        tap(t + 2000, x)
        confirmed()
        assertEquals(1, flank.size)
    }

    @Test
    fun focusFlankHoldAndMultiPointerPinchNeverTune() {
        val p = FrequencyProjection.listeningCentered(100_000_000, 2_000_000, 100_000_000, 2.0)
        val factors = mutableListOf<Float>()
        val held = mutableListOf<Double>()
        val gestures =
            GraphGestures(
                RuntimeEnvironment.getApplication(),
                { false },
                { 400 },
                {},
                { _, _ -> fail("Legacy inspect") },
                { fail("Legacy tune") },
                { _, _ -> fail("Pinch tuned") },
                focus = {
                    FocusGraphActions(
                        p,
                        { _, _, _ -> fail("Inspected") },
                        { fail("Tuned") },
                        { held.add(it) },
                        { fail("Drag tuned") },
                        { factors.add(it) },
                    )
                },
            )
        fun touch(t: Long, offset: Long, action: Int, vararg xs: Float) {
            val props =
                Array(xs.size) { i ->
                    MotionEvent.PointerProperties().apply {
                        id = i
                        toolType = MotionEvent.TOOL_TYPE_FINGER
                    }
                }
            val coords =
                Array(xs.size) { i ->
                    MotionEvent.PointerCoords().apply {
                        x = xs[i]
                        y = 100f
                        pressure = 1f
                        size = 1f
                    }
                }
            val e =
                MotionEvent.obtain(
                    t,
                    t + offset,
                    action,
                    xs.size,
                    props,
                    coords,
                    0,
                    0,
                    1f,
                    1f,
                    0,
                    0,
                    android.view.InputDevice.SOURCE_TOUCHSCREEN,
                    0,
                )
            gestures.touch(e)
            e.recycle()
        }
        val hold = android.os.SystemClock.uptimeMillis()
        touch(hold, 0, MotionEvent.ACTION_DOWN, 20f)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1200))
        touch(hold, 1201, MotionEvent.ACTION_UP, 20f)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(400))
        assertEquals(p.frequencyAt(.05), held.single(), 1.0)
        val t = android.os.SystemClock.uptimeMillis() + 10
        touch(t, 0, MotionEvent.ACTION_DOWN, 160f)
        touch(
            t,
            10,
            MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
            160f,
            240f,
        )
        touch(t, 50, MotionEvent.ACTION_MOVE, 100f, 300f)
        touch(t, 90, MotionEvent.ACTION_MOVE, 70f, 330f)
        touch(t, 130, MotionEvent.ACTION_MOVE, 40f, 360f)
        touch(
            t,
            140,
            MotionEvent.ACTION_POINTER_UP or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
            40f,
            360f,
        )
        touch(t, 150, MotionEvent.ACTION_UP, 40f)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(400))
        assertTrue(factors.isNotEmpty())
        assertTrue(factors.all { it.isFinite() && it > 0f })
        assertEquals(1, held.size)
    }

    @Test
    fun flankSingleTapTunesBothSidesAndAllDragsTuneUsingPointerDownProjection() {
        val context = RuntimeEnvironment.getApplication()
        val original =
            FrequencyProjection.listeningCentered(100_000_000, 2_000_000, 100_000_000, 2.0)
        var current = original
        var locked = false
        val read = mutableListOf<Double>()
        val tune = mutableListOf<Double>()
        val tuneDrags = mutableListOf<Double>()
        val held = mutableListOf<Double>()
        val gestures =
            GraphGestures(
                context,
                { locked },
                { 400 },
                {},
                { _, _ -> fail("Legacy inspection in focus mode") },
                { fail("Legacy tune in focus mode") },
                { _, _ -> fail("Legacy drag in focus mode") },
                focus = {
                    FocusGraphActions(
                        current,
                        { hz, _, _ -> read.add(hz) },
                        { tune.add(it) },
                        { held.add(it) },
                        { tuneDrags.add(it) },
                        {},
                    )
                },
            )
        fun event(t: Long, elapsed: Long, action: Int, x: Float) {
            val e = MotionEvent.obtain(t, t + elapsed, action, x, 50f, 0)
            gestures.touch(e)
            e.recycle()
        }
        fun tap(t: Long, x: Float) {
            event(t, 0, MotionEvent.ACTION_DOWN, x)
            event(t, 30, MotionEvent.ACTION_UP, x)
        }
        fun waitTap() = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(400))
        val t = android.os.SystemClock.uptimeMillis()
        tap(t, 20f)
        assertTrue(tune.isEmpty())
        current = FrequencyProjection.listeningCentered(100_000_000, 2_000_000, 99_200_000, 2.0)
        waitTap()
        assertEquals(original.frequencyAt(.05), tune.single(), 1.0)
        assertTrue(read.isEmpty())
        current = original
        tap(t + 600, 380f)
        waitTap()
        assertEquals(original.frequencyAt(.95), tune.last(), 1.0)
        assertEquals(2, tune.size)
        // Double tap in a flank tunes once, rather than applying an earlier single tap.
        tap(t + 1200, 20f)
        tap(t + 1320, 20f)
        waitTap()
        assertEquals(3, tune.size)
        assertEquals(original.frequencyAt(.05), tune.last(), 1.0)
        tap(t + 1900, 200f)
        waitTap()
        assertEquals(100e6, read.single(), 1.0)
        assertEquals(3, tune.size)
        // The projection may update during a drag as the radio tunes. Keep its initial scale.
        event(t + 2500, 0, MotionEvent.ACTION_DOWN, 20f)
        event(t + 2500, 40, MotionEvent.ACTION_MOVE, 120f)
        current = FrequencyProjection.listeningCentered(100_000_000, 2_000_000, 99_400_000, 2.0)
        event(t + 2500, 80, MotionEvent.ACTION_MOVE, 200f)
        event(t + 2500, 100, MotionEvent.ACTION_UP, 200f)
        assertTrue(tuneDrags.isNotEmpty())
        assertTrue(tuneDrags.all { it < 0 })
        assertEquals(original.frequencyAt(.05) - original.frequencyAt(.5), tuneDrags.sum(), 1.0)
        tuneDrags.clear()
        current = original
        event(t + 3100, 0, MotionEvent.ACTION_DOWN, 200f)
        event(t + 3100, 40, MotionEvent.ACTION_MOVE, 40f)
        event(t + 3100, 80, MotionEvent.ACTION_MOVE, 10f)
        event(t + 3100, 100, MotionEvent.ACTION_UP, 10f)
        assertTrue(tuneDrags.all { it > 0 })
        assertEquals(original.frequencyAt(.5) - original.frequencyAt(.025), tuneDrags.sum(), 1.0)
        locked = true
        tap(t + 3900, 20f)
        waitTap()
        assertEquals(3, tune.size)
    }

    @Test
    fun blankPartOfAnEdgeProjectionDoesNotTune() {
        val p = FrequencyProjection.listeningCentered(100_000_000, 2_000_000, 99_000_000, 2.0)
        val tune = mutableListOf<Double>()
        val actions =
            FocusGraphActions(p, { _, _, _ -> }, { tune.add(it) }, dragHz = {}, pinch = {})
        val g = FocusGraphGesture(actions, 400, 20f)
        g.tuneAt(20f)
        assertTrue(tune.isEmpty())
        g.tuneAt(380f)
        assertEquals(p.frequencyAt(.95), tune.single(), 1.0)
    }

    @Test
    fun singleTapInspectsDoubleTapTunesAndLockBlocksBoth() {
        var inspected = 0
        var tuned = 0
        var locked = false
        val gestures =
            GraphGestures(
                RuntimeEnvironment.getApplication(),
                { locked },
                { 400 },
                {},
                { _, _ -> inspected++ },
                { tuned++ },
                { _, _ -> },
            )
        fun tap(time: Long) {
            listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP).forEachIndexed { index, action ->
                val event = MotionEvent.obtain(time, time + index * 30, action, 100f, 50f, 0)
                gestures.touch(event)
                event.recycle()
            }
        }
        tap(0)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(400))
        assertEquals(1, inspected)
        assertEquals(0, tuned)
        tap(500)
        tap(620)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(400))
        assertEquals(1, tuned)
        locked = true
        tap(1500)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(400))
        assertEquals(1, tuned)
    }

    @Test
    fun holdingSpectrumReportsItsHorizontalPositionOnce() {
        val positions = mutableListOf<Float>()
        val gestures =
            GraphGestures(
                RuntimeEnvironment.getApplication(),
                { false },
                { 400 },
                {},
                { _, _ -> fail("Hold inspected a sample") },
                { fail("Hold tuned the receiver") },
                { _, _ -> fail("Hold changed the viewport") },
                { positions.add(it) },
            )
        val time = android.os.SystemClock.uptimeMillis()
        val down = MotionEvent.obtain(time, time, MotionEvent.ACTION_DOWN, 100f, 50f, 0)
        gestures.touch(down)
        down.recycle()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1200))
        val up = MotionEvent.obtain(time, time + 1201, MotionEvent.ACTION_UP, 100f, 50f, 0)
        gestures.touch(up)
        up.recycle()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(400))
        assertEquals(listOf(.25f), positions)
    }

    @Test
    fun holdingWaterfallDoesNotInspectOrTune() {
        val waterfall = WaterfallView(RuntimeEnvironment.getApplication())
        waterfall.layout(0, 0, 400, 200)
        waterfall.onTune = { fail("Hold tuned the receiver") }
        waterfall.onInspect = { _, _ -> fail("Hold inspected a sample") }
        val time = android.os.SystemClock.uptimeMillis()
        val down = MotionEvent.obtain(time, time, MotionEvent.ACTION_DOWN, 100f, 50f, 0)
        waterfall.onTouchEvent(down)
        down.recycle()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1200))
        val up = MotionEvent.obtain(time, time + 1201, MotionEvent.ACTION_UP, 100f, 50f, 0)
        waterfall.onTouchEvent(up)
        up.recycle()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(400))
    }
}
