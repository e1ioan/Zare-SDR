package dev.carpathian.sdr

import android.os.Looper
import android.view.View
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
@LooperMode(LooperMode.Mode.PAUSED)
class DmrPanelLayoutTest {
    @Test fun opensAndMeasuresInPortrait() = measurePanel(1080, 1920)

    @Test fun opensAndMeasuresInLandscape() = measurePanel(1920, 1080)

    @Test fun messagesMeasureInPortrait() = measurePanel(1080, 1920, true)

    @Test fun messagesMeasureInLandscape() = measurePanel(1920, 1080, true)

    @Test fun locationsMeasureInPortrait() = measurePanel(1080, 1920, locations = true)

    @Test fun locationsMeasureInLandscape() = measurePanel(1920, 1080, locations = true)

    private fun measurePanel(
        width: Int,
        height: Int,
        messages: Boolean = false,
        locations: Boolean = false,
    ) {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            val activity = controller.get()
            activity.setContent {
                MaterialTheme {
                    if (messages || locations)
                        ReceiverPanel(
                            "Messages",
                            false,
                            {},
                            scrollable = false,
                            fullWindow = true,
                        ) {
                            Column(Modifier.fillMaxSize()) {
                                if (locations)
                                    DmrLocationsContent(
                                        DmrMessageSnapshot(),
                                        false,
                                        {},
                                        Modifier.weight(1f),
                                    )
                                else
                                    DmrMessagesContent(
                                        DmrMessageSnapshot(),
                                        false,
                                        false,
                                        {},
                                        Modifier.weight(1f),
                                    )
                            }
                        }
                    else DmrPanel(DmrCoordinator(), false, {}, {}, audioState = RadioState())
                }
            }
            measure(activity.window.decorView, width, height)
            shadowOf(Looper.getMainLooper()).idle()
            val dialog = ShadowDialog.getLatestDialog()
            assertNotNull("Selecting DMR must open its dialog", dialog)
            measure(dialog.window!!.decorView, width, height)
            shadowOf(Looper.getMainLooper()).idle()
            dialog.dismiss()
        } finally {
            controller.pause().stop().destroy()
        }
    }

    private fun measure(view: View, width: Int, height: Int) {
        view.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY),
        )
        view.layout(0, 0, width, height)
    }
}
