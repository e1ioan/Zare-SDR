package dev.carpathian.sdr

import android.app.Activity
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.view.ViewGroup
import android.view.WindowManager
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class DecoderWindowTest {
    @Test
    @Config(sdk = [26], manifest = Config.NONE)
    fun decoderWindowStillWorksBeforeDisplayCutoutApiExists() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        try {
            val window = controller.get().window
            configureDecoderWindow(window, Color.BLACK)
            assertEquals(ViewGroup.LayoutParams.MATCH_PARENT, window.attributes.width)
            assertEquals(ViewGroup.LayoutParams.MATCH_PARENT, window.attributes.height)
            assertEquals(Color.BLACK, (window.decorView.background as ColorDrawable).color)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun decoderFillsWindowAndCoversReceiverBehindCutout() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        try {
            val window = controller.get().window
            configureDecoderWindow(window, Color.BLACK)
            assertEquals(ViewGroup.LayoutParams.MATCH_PARENT, window.attributes.width)
            assertEquals(ViewGroup.LayoutParams.MATCH_PARENT, window.attributes.height)
            assertEquals(
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES,
                window.attributes.layoutInDisplayCutoutMode,
            )
            assertEquals(Color.BLACK, (window.decorView.background as ColorDrawable).color)
            assertEquals(255, Color.alpha((window.decorView.background as ColorDrawable).color))
        } finally {
            controller.pause().stop().destroy()
        }
    }
}
