package dev.carpathian.sdr

import android.app.Activity
import android.app.Dialog
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class LiveScreenAwakeTest {
    private class Owner : LifecycleOwner {
        val registry = LifecycleRegistry(this)
        override val lifecycle: Lifecycle
            get() = registry
    }

    @Test
    fun receiverAndDecoderWindowsStayAwakeUntilStopOrBackground() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val dialog = Dialog(activity).also { it.show() }
        val owner = Owner()
        owner.registry.currentState = Lifecycle.State.RESUMED
        val main = LiveScreenAwake(activity.window.decorView, owner.lifecycle)
        val decoder = LiveScreenAwake(dialog.window!!.decorView, owner.lifecycle)
        try {
            assertFalse(activity.window.decorView.keepScreenOn)
            main.update(true)
            decoder.update(true)
            assertTrue(activity.window.decorView.keepScreenOn)
            assertTrue(dialog.window!!.decorView.keepScreenOn)
            owner.registry.currentState =
                Lifecycle.State.STARTED // visible, e.g. transient focus loss
            assertTrue(dialog.window!!.decorView.keepScreenOn)
            owner.registry.currentState = Lifecycle.State.CREATED // app backgrounded
            assertFalse(activity.window.decorView.keepScreenOn)
            assertFalse(dialog.window!!.decorView.keepScreenOn)
            owner.registry.currentState = Lifecycle.State.RESUMED
            assertTrue(dialog.window!!.decorView.keepScreenOn)
            main.update(false)
            decoder.update(false)
            assertFalse(activity.window.decorView.keepScreenOn)
            assertFalse(dialog.window!!.decorView.keepScreenOn)
        } finally {
            decoder.close()
            main.close()
            dialog.dismiss()
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun closingOrRotatingDecoderReleasesOnlyItsOwnView() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val owner = Owner()
        owner.registry.currentState = Lifecycle.State.RESUMED
        val main = LiveScreenAwake(activity.window.decorView, owner.lifecycle)
        val dialog = Dialog(activity).also { it.show() }
        val decoder = LiveScreenAwake(dialog.window!!.decorView, owner.lifecycle)
        try {
            main.update(true)
            decoder.update(true)
            decoder.close()
            assertFalse(dialog.window!!.decorView.keepScreenOn)
            assertTrue(activity.window.decorView.keepScreenOn)
            decoder.update(true) // disposed owner cannot re-arm on a late update
            assertFalse(dialog.window!!.decorView.keepScreenOn)
            owner.registry.currentState = Lifecycle.State.DESTROYED
            assertFalse(activity.window.decorView.keepScreenOn)
        } finally {
            decoder.close()
            main.close()
            dialog.dismiss()
            controller.pause().stop().destroy()
        }
    }
}
