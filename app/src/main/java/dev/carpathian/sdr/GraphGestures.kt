package dev.carpathian.sdr

import android.content.Context
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import dev.carpathian.sdr.core.PlotRegion

/** Shared touch arbitration for both plots. A multi-pointer sequence cannot tune. */
internal class GraphGestures(
    context: Context,
    private val locked: () -> Boolean,
    private val width: () -> Int,
    private val start: () -> Unit,
    private val inspect: (Float, Float) -> Unit,
    private val tune: (Float) -> Unit,
    private val transform: (Float, Float) -> Unit,
    private val menu: ((Float) -> Unit)? = null,
    private val focus: (MotionEvent) -> FocusGraphActions? = { null },
    private val tapActionAtDown: (MotionEvent) -> (() -> Unit)? = { null },
) {
    private val snapRadiusPx = 20f * context.resources.displayMetrics.density
    private var multiple = false
    private var down: FocusGraphGesture? = null
    private var previous: FocusGraphGesture? = null
    private var downTime = -1L
    private var previousTime = -1L
    private var tapAction: (() -> Unit)? = null
    private var previousTapAction: (() -> Unit)? = null

    private fun snapshot(e: MotionEvent) =
        if (e.downTime == downTime) down else if (e.downTime == previousTime) previous else null

    private val scale =
        ScaleGestureDetector(
            context,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScale(detector: ScaleGestureDetector): Boolean {
                    val g = down
                    if (g != null) {
                        if (!multiple) return false
                        g.actions.pinch(detector.scaleFactor)
                    } else transform(detector.scaleFactor, 0f)
                    return true
                }
            },
        )
    private val gesture =
        GestureDetector(
            context,
            object : GestureDetector.SimpleOnGestureListener() {
                override fun onDown(e: MotionEvent) = true

                override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                    if (!locked() && !multiple) {
                        val action =
                            when (e.downTime) {
                                downTime -> tapAction
                                previousTime -> previousTapAction
                                else -> null
                            }
                        if (action != null) {
                            action()
                            return true
                        }
                        val g = snapshot(e)
                        if (g != null) {
                            if (g.region == PlotRegion.FOCUS) g.actions.inspect(g.hz(e.x), e.x, e.y)
                            else g.tuneFlankAt(e.x, snapRadiusPx)
                        } else inspect(e.x, e.y)
                    }
                    return true
                }

                override fun onDoubleTap(e: MotionEvent): Boolean {
                    if (!locked() && !multiple && width() > 0) {
                        val g = snapshot(e)
                        if (g != null) g.tuneAt(e.x) else tune(e.x / width())
                    }
                    return true
                }

                override fun onLongPress(e: MotionEvent) {
                    val plotWidth = width()
                    if (!locked() && !multiple && plotWidth > 0) {
                        val g = snapshot(e)
                        if (g != null) g.actions.menu?.invoke(g.hz(e.x))
                        else menu?.invoke(e.x / plotWidth)
                    }
                }

                override fun onScroll(
                    a: MotionEvent?,
                    b: MotionEvent,
                    dx: Float,
                    dy: Float,
                ): Boolean {
                    if (!locked() && !multiple && width() > 0) {
                        val g = down
                        if (g != null) g.actions.dragHz(g.deltaHz(b.x, dx))
                        else transform(1f, -dx / width())
                    }
                    return true
                }
            },
        )

    fun touch(event: MotionEvent): Boolean {
        if (locked()) return true
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            multiple = false
            previous = down
            previousTime = downTime
            previousTapAction = tapAction
            downTime = event.downTime
            tapAction = tapActionAtDown(event)
            down =
                focus(event)
                    ?.takeIf { width() > 0 }
                    ?.let { FocusGraphGesture(it, width(), event.x) }
            start()
        }
        if (event.pointerCount > 1) multiple = true
        scale.onTouchEvent(event)
        gesture.onTouchEvent(event)
        return true
    }
}
