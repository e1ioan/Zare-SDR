package dev.carpathian.sdr

import android.content.Context
import android.hardware.SensorManager
import android.view.MotionEvent
import android.view.Surface
import android.view.View
import android.widget.FrameLayout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE)
class SatelliteInteractionTest {
    private class ScrollParent(context: Context) : FrameLayout(context) {
        var blocked = false
        var intercepted = false

        override fun requestDisallowInterceptTouchEvent(disallowIntercept: Boolean) {
            blocked = disallowIntercept
            super.requestDisallowInterceptTouchEvent(disallowIntercept)
        }

        override fun onInterceptTouchEvent(event: MotionEvent): Boolean {
            if (event.actionMasked == MotionEvent.ACTION_MOVE) intercepted = true
            return event.actionMasked == MotionEvent.ACTION_MOVE
        }
    }

    @Test
    fun mapOwnsDragUntilLiftAndProtectsAgainstChildReset() {
        val context = RuntimeEnvironment.getApplication()
        val parent = ScrollParent(context)
        val frame = ExclusiveMapGestureFrame(context)
        val received = mutableListOf<Int>()
        frame.addView(
            object : View(context) {
                override fun onTouchEvent(event: MotionEvent): Boolean {
                    received += event.actionMasked
                    // Some native gesture handlers release this flag while switching gestures.
                    this.parent.requestDisallowInterceptTouchEvent(false)
                    return true
                }
            },
            FrameLayout.LayoutParams(-1, -1),
        )
        parent.addView(frame, FrameLayout.LayoutParams(-1, -1))
        parent.measure(
            View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
        )
        parent.layout(0, 0, 400, 400)
        fun send(action: Int) {
            val event = MotionEvent.obtain(0, 10, action, 100f, 100f, 0)
            try {
                parent.dispatchTouchEvent(event)
            } finally {
                event.recycle()
            }
        }
        send(MotionEvent.ACTION_DOWN)
        assertTrue(parent.blocked)
        fun multi(action: Int) {
            val properties =
                Array(2) { i ->
                    MotionEvent.PointerProperties().apply {
                        id = i
                        toolType = MotionEvent.TOOL_TYPE_FINGER
                    }
                }
            val coordinates =
                Array(2) { i ->
                    MotionEvent.PointerCoords().apply {
                        x = 100f + i * 60
                        y = 100f
                        pressure = 1f
                        size = 1f
                    }
                }
            val event =
                MotionEvent.obtain(
                    0,
                    10,
                    action or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
                    2,
                    properties,
                    coordinates,
                    0,
                    0,
                    1f,
                    1f,
                    0,
                    0,
                    0,
                    0,
                )
            try {
                parent.dispatchTouchEvent(event)
            } finally {
                event.recycle()
            }
        }
        multi(MotionEvent.ACTION_POINTER_DOWN)
        multi(MotionEvent.ACTION_POINTER_UP)
        assertTrue(parent.blocked)
        send(MotionEvent.ACTION_MOVE)
        assertFalse(parent.intercepted)
        assertTrue(parent.blocked)
        send(MotionEvent.ACTION_UP)
        assertFalse(parent.blocked)
        assertEquals(
            listOf(
                MotionEvent.ACTION_DOWN,
                MotionEvent.ACTION_POINTER_DOWN,
                MotionEvent.ACTION_POINTER_UP,
                MotionEvent.ACTION_MOVE,
                MotionEvent.ACTION_UP,
            ),
            received,
        )
        send(MotionEvent.ACTION_DOWN)
        send(MotionEvent.ACTION_CANCEL)
        assertFalse(parent.blocked)
    }

    @Test
    fun compassAxesFollowAllDisplayRotations() {
        val matrix = FloatArray(9)
        SensorManager.getRotationMatrixFromVector(matrix, floatArrayOf(0f, 0f, 0f, 1f))
        listOf(Surface.ROTATION_0, Surface.ROTATION_90, Surface.ROTATION_180, Surface.ROTATION_270)
            .forEachIndexed { i, rotation ->
                val screen = FloatArray(9)
                val (x, y) = satelliteCompassAxes(rotation)
                assertTrue(SensorManager.remapCoordinateSystem(matrix, x, y, screen))
                val azimuth = SensorManager.getOrientation(screen, FloatArray(3))[0]
                val degrees = (Math.toDegrees(azimuth.toDouble()) + 360) % 360
                assertEquals(i * 90.0, degrees, 1e-4)
            }
    }
}
