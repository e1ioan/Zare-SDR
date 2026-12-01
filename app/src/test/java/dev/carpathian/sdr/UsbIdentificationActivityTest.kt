package dev.carpathian.sdr

import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import dev.carpathian.sdr.rsp.UsbIdentificationActivity
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class UsbIdentificationActivityTest {
    private fun views(view: View): List<View> =
        listOf(view) +
            (if (view is ViewGroup) (0 until view.childCount).flatMap { views(view.getChildAt(it)) }
            else emptyList())

    @Test
    fun probeRequiresIdentifiedHardwareAndClosesItsLease() {
        val controller = Robolectric.buildActivity(UsbIdentificationActivity::class.java).setup()
        try {
            assertTrue(UsbIdentificationAccess.active())
            val allViews = views(controller.get().window.decorView)
            val labels = allViews.filterIsInstance<TextView>().map { it.text.toString() }
            assertTrue(labels.contains("No USB device attached"))
            assertTrue(labels.contains("Copy report"))
            val probeButtons =
                allViews.filterIsInstance<Button>().filter {
                    it.text.startsWith("Load RSP1A") || it.text.contains("stream ·")
                }
            assertEquals(3, probeButtons.size)
            val preview =
                allViews.filterIsInstance<Button>().single {
                    it.text.startsWith("FM audio + spectrum")
                }
            assertFalse(preview.isEnabled)
            assertTrue(probeButtons.none { it.isEnabled })
        } finally {
            controller.pause().stop().destroy()
        }
        // Worker ownership is deliberately released asynchronously, after any FD cleanup.
        repeat(100) {
            shadowOf(Looper.getMainLooper()).idle()
            if (!UsbIdentificationAccess.active()) return
            Thread.sleep(10)
        }
        fail("Descriptor worker did not release ownership")
    }
}
