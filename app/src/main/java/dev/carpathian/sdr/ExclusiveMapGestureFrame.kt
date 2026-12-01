package dev.carpathian.sdr

import android.content.Context
import android.view.MotionEvent
import android.widget.FrameLayout

/** A gesture that begins inside a map stays there, including multi-touch and child resets. */
internal class ExclusiveMapGestureFrame(context: Context) : FrameLayout(context) {
    private var gestureActive = false

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) gestureActive = true
        if (gestureActive) super.requestDisallowInterceptTouchEvent(true)
        return try {
            super.dispatchTouchEvent(event)
        } finally {
            if (
                event.actionMasked == MotionEvent.ACTION_UP ||
                    event.actionMasked == MotionEvent.ACTION_CANCEL
            ) {
                releaseGesture()
            }
        }
    }

    override fun requestDisallowInterceptTouchEvent(disallowIntercept: Boolean) {
        super.requestDisallowInterceptTouchEvent(gestureActive || disallowIntercept)
    }

    override fun onDetachedFromWindow() {
        releaseGesture()
        super.onDetachedFromWindow()
    }

    private fun releaseGesture() {
        gestureActive = false
        super.requestDisallowInterceptTouchEvent(false)
        // ViewGroup may already have cleared its own flag while dispatching UP/CANCEL.
        // Its no-op short circuit must not leave the Compose/scroll parent blocked.
        parent?.requestDisallowInterceptTouchEvent(false)
    }
}
