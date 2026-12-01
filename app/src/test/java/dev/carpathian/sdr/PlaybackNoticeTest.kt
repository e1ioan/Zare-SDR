package dev.carpathian.sdr

import android.app.Notification
import android.content.Intent
import android.media.session.MediaController
import android.media.session.MediaSession
import dev.carpathian.sdr.core.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class PlaybackNoticeTest {
    @Test
    fun liveAndFileReturnToTheirExplicitDestinationWithoutRestartingReception() {
        val context = RuntimeEnvironment.getApplication()
        val live = PlaybackNotice.intent(context, false)
        val file = PlaybackNotice.intent(context, true)
        assertEquals("Radio", live.getStringExtra(PlaybackNotice.DESTINATION))
        assertEquals("Library", file.getStringExtra(PlaybackNotice.DESTINATION))
        assertEquals(MainActivity::class.java.name, live.component!!.className)
        assertTrue(live.flags and Intent.FLAG_ACTIVITY_CLEAR_TOP != 0)
        assertTrue(live.flags and Intent.FLAG_ACTIVITY_SINGLE_TOP != 0)
        assertEquals(
            "Radio",
            shadowOf(PlaybackNotice.open(context, false))
                .savedIntent
                .getStringExtra(PlaybackNotice.DESTINATION),
        )
    }

    @Test
    fun mediaNoticeKeepsStopAndExposesMuteStateWithoutReceiverRestart() {
        val controller = Robolectric.buildService(RadioService::class.java).create()
        try {
            val service = controller.get()
            val method =
                RadioService::class
                    .java
                    .getDeclaredMethod(
                        "notification",
                        RadioState::class.java,
                        WavPlaybackState::class.java,
                        Boolean::class.javaPrimitiveType,
                    )
                    .apply { isAccessible = true }
            val notice =
                method.invoke(service, RadioState(running = true), WavPlaybackState(), false)
                    as Notification
            assertTrue(notice.flags and Notification.FLAG_ONGOING_EVENT != 0)
            assertFalse(notice.flags and Notification.FLAG_AUTO_CANCEL != 0)
            assertEquals(listOf("Open", "Mute", "Stop"), notice.actions.map { it.title.toString() })
            assertEquals(
                "dev.carpathian.sdr.TOGGLE_WAV",
                shadowOf(notice.actions[1].actionIntent).savedIntent.action,
            )
            assertEquals(
                "dev.carpathian.sdr.STOP",
                shadowOf(notice.actions[2].actionIntent).savedIntent.action,
            )
            val muted =
                method.invoke(
                    service,
                    RadioState(running = true, muted = true),
                    WavPlaybackState(),
                    false,
                ) as Notification
            assertEquals(
                listOf("Open", "Unmute", "Stop"),
                muted.actions.map { it.title.toString() },
            )
            val mixed =
                method.invoke(service, RadioState(running = true), WavPlaybackState(), true)
                    as Notification
            assertEquals(listOf("Open", "Mute", "Stop"), mixed.actions.map { it.title.toString() })
            assertEquals(
                Notification.MediaStyle::class.java.name,
                notice.extras.getString(Notification.EXTRA_TEMPLATE),
            )
            assertNull(mixed.extras.getString(Notification.EXTRA_TEMPLATE))
            assertFalse(mixed.extras.containsKey(Notification.EXTRA_MEDIA_SESSION))
            val stopped =
                method.invoke(service, RadioState(), WavPlaybackState(), false) as Notification
            assertEquals(listOf("Open", "Stop"), stopped.actions.map { it.title.toString() })
            assertEquals(
                "Radio",
                shadowOf(notice.contentIntent)
                    .savedIntent
                    .getStringExtra(PlaybackNotice.DESTINATION),
            )
            // Robolectric API28 stubs MediaSession's binder: System UI/session-card
            // launching is device acceptance, not a simulated MediaController assertion.

        } finally {
            controller.destroy()
        }
    }
}
