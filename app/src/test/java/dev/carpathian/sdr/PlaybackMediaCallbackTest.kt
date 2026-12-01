package dev.carpathian.sdr

import android.content.Intent
import android.media.session.PlaybackState
import android.view.KeyEvent
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class PlaybackMediaCallbackTest {
    private class Fixture {
        var wav = false
        var running = true
        var muted = false
        val events = mutableListOf<String>()
        val callback =
            PlaybackMediaCallback(
                wavActive = { wav },
                pauseWav = { events.add("pause") },
                resumeWav = { events.add("play") },
                seekWav = { events.add("seek:$it") },
                stopPlayback = {
                    events.add("stop")
                    running = false
                },
                receiverActive = { running },
                receiverMuted = { muted },
                setReceiverMuted = {
                    muted = it
                    events.add("mute:$it")
                },
                log = {},
            )

        fun button(code: Int, action: Int, repeat: Int = 0): Boolean =
            callback.onMediaButtonEvent(
                Intent(Intent.ACTION_MEDIA_BUTTON)
                    .putExtra(Intent.EXTRA_KEY_EVENT, KeyEvent(0, 0, action, code, repeat))
            )
    }

    @Test
    fun receiverPauseIsIdempotentPlayUnmutesAndNeitherStopsAcquisition() {
        val f = Fixture()
        repeat(3) { f.callback.onPause() }
        assertEquals(listOf("mute:true"), f.events)
        assertTrue(f.running)
        repeat(2) { f.callback.onPlay() }
        f.callback.onSeekTo(1000)
        assertEquals(listOf("mute:true", "mute:false"), f.events)
        assertTrue(f.running)
    }

    @Test
    fun toggleButtonsActOncePerPressIncludingHeadsetHook() {
        for (code in listOf(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_HEADSETHOOK)) {
            val f = Fixture()
            assertTrue(f.button(code, KeyEvent.ACTION_DOWN))
            assertTrue(f.muted)
            assertTrue(f.button(code, KeyEvent.ACTION_DOWN, repeat = 1))
            assertTrue(f.button(code, KeyEvent.ACTION_UP))
            assertEquals(listOf("mute:true"), f.events)
            assertTrue(f.button(code, KeyEvent.ACTION_DOWN))
            assertTrue(f.button(code, KeyEvent.ACTION_UP))
            assertEquals(listOf("mute:true", "mute:false"), f.events)
            assertTrue(f.running)
        }
    }

    @Test
    fun explicitHeadsetPlayPauseKeysAreConsumedOnceAndPlayClearsMute() {
        val f = Fixture()
        for (code in listOf(KeyEvent.KEYCODE_MEDIA_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY)) {
            assertTrue(f.button(code, KeyEvent.ACTION_DOWN))
            assertEquals(code == KeyEvent.KEYCODE_MEDIA_PAUSE, f.muted)
            assertTrue(f.button(code, KeyEvent.ACTION_DOWN, repeat = 1))
            assertTrue(f.button(code, KeyEvent.ACTION_UP))
        }
        assertEquals(listOf("mute:true", "mute:false"), f.events)
        repeat(2) { f.button(KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.ACTION_DOWN) }
        assertEquals(listOf("mute:true", "mute:false"), f.events)
        assertTrue(f.running)
    }

    @Test
    fun repeatedHeadsetPauseKeysToggleButTransportPauseStaysIdempotent() {
        val f = Fixture()
        f.button(KeyEvent.KEYCODE_MEDIA_PAUSE, KeyEvent.ACTION_DOWN)
        assertTrue(f.muted)
        f.button(KeyEvent.KEYCODE_MEDIA_PAUSE, KeyEvent.ACTION_DOWN, repeat = 1)
        f.button(KeyEvent.KEYCODE_MEDIA_PAUSE, KeyEvent.ACTION_UP)
        assertTrue(f.muted)
        f.button(KeyEvent.KEYCODE_MEDIA_PAUSE, KeyEvent.ACTION_DOWN)
        f.button(KeyEvent.KEYCODE_MEDIA_PAUSE, KeyEvent.ACTION_UP)
        assertFalse(f.muted)
        f.callback.onPause()
        f.callback.onPause()
        assertTrue(f.muted)
        assertEquals(listOf("mute:true", "mute:false", "mute:true"), f.events)
        f.button(KeyEvent.KEYCODE_MEDIA_PAUSE, KeyEvent.ACTION_DOWN)
        assertFalse(f.muted)
        assertTrue(f.running)
    }

    @Test
    fun explicitStopStillStopsAndLatePlayCannotStartAnything() {
        val f = Fixture()
        f.callback.onPause()
        f.callback.onStop()
        f.callback.onPlay()
        f.callback.onPause()
        f.button(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.ACTION_DOWN)
        assertEquals(listOf("mute:true", "stop"), f.events)
        assertFalse(f.running)
        assertTrue(f.muted)
    }

    @Test
    fun wavRetainsPauseResumeSeekAndDispatchReadsCurrentMode() {
        val f = Fixture()
        f.wav = true
        f.running = false
        f.callback.onPause()
        f.callback.onPlay()
        f.callback.onSeekTo(1200)
        assertEquals(listOf("pause", "play", "seek:1200"), f.events)
        assertFalse(f.muted)
        f.wav = false
        f.running = true
        f.callback.onPause()
        f.callback.onPlay()
        f.callback.onSeekTo(2400)
        assertEquals(listOf("pause", "play", "seek:1200", "mute:true", "mute:false"), f.events)
    }

    @Test
    fun mediaActionsExposeReceiverToggleWithoutSeekAndWavSeekRemains() {
        val receiver = playbackMediaActions(false, true)
        for (action in
            listOf(
                PlaybackState.ACTION_STOP,
                PlaybackState.ACTION_PLAY,
                PlaybackState.ACTION_PAUSE,
                PlaybackState.ACTION_PLAY_PAUSE,
            )) {
            assertTrue(receiver and action != 0L)
            assertTrue(playbackMediaActions(true) and action != 0L)
        }
        assertEquals(0L, receiver and PlaybackState.ACTION_SEEK_TO)
        assertTrue(playbackMediaActions(true) and PlaybackState.ACTION_SEEK_TO != 0L)
        assertEquals(PlaybackState.ACTION_STOP, playbackMediaActions(false, false))
    }

    @Test
    fun mutedReceiverReportsPausedWithoutReportingStopped() {
        assertEquals(PlaybackState.STATE_PLAYING, receiverMediaState(true, false))
        assertEquals(PlaybackState.STATE_PAUSED, receiverMediaState(true, true))
        assertEquals(PlaybackState.STATE_STOPPED, receiverMediaState(false, true))
    }
}
