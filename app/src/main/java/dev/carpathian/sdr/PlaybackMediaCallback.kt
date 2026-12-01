package dev.carpathian.sdr

import android.content.Intent
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.view.KeyEvent

internal fun playbackMediaActions(wavActive: Boolean, receiverActive: Boolean = false): Long {
    val transport =
        PlaybackState.ACTION_STOP or
            PlaybackState.ACTION_PAUSE or
            PlaybackState.ACTION_PLAY or
            PlaybackState.ACTION_PLAY_PAUSE
    return when {
        wavActive -> transport or PlaybackState.ACTION_SEEK_TO
        receiverActive -> transport
        else -> PlaybackState.ACTION_STOP
    }
}

internal fun receiverMediaState(active: Boolean, muted: Boolean): Int =
    when {
        !active -> PlaybackState.STATE_STOPPED
        muted -> PlaybackState.STATE_PAUSED
        else -> PlaybackState.STATE_PLAYING
    }

/** Media Pause mutes receiver output; its acquisition, decoders and recordings keep running. */
internal class PlaybackMediaCallback(
    private val wavActive: () -> Boolean,
    private val pauseWav: () -> Unit,
    private val resumeWav: () -> Unit,
    private val seekWav: (Long) -> Unit,
    private val stopPlayback: () -> Unit,
    private val receiverActive: () -> Boolean,
    private val receiverMuted: () -> Boolean,
    private val setReceiverMuted: (Boolean) -> Unit,
    private val log: (String) -> Unit,
) : MediaSession.Callback() {
    override fun onStop() = stopPlayback()

    private fun muteReceiver(value: Boolean) {
        if (receiverActive() && receiverMuted() != value) {
            setReceiverMuted(value)
            log("MEDIA Receiver ${if (value) "muted" else "unmuted"}")
        }
    }

    override fun onPause() {
        log("MEDIA Pause wav=${wavActive()} receiver=${receiverActive()} muted=${receiverMuted()}")
        if (wavActive()) pauseWav() else muteReceiver(true)
    }

    override fun onPlay() {
        log("MEDIA Play wav=${wavActive()} receiver=${receiverActive()} muted=${receiverMuted()}")
        if (wavActive()) resumeWav() else muteReceiver(false)
    }

    override fun onSeekTo(pos: Long) {
        if (wavActive()) seekWav(pos)
    }

    override fun onMediaButtonEvent(intent: Intent): Boolean {
        // WAV retains Android's normal play/pause dispatch and its file clock.
        if (wavActive() || !receiverActive() || intent.action != Intent.ACTION_MEDIA_BUTTON)
            return super.onMediaButtonEvent(intent)
        @Suppress("DEPRECATION")
        val event =
            intent.getParcelableExtra<KeyEvent>(Intent.EXTRA_KEY_EVENT)
                ?: return super.onMediaButtonEvent(intent)
        val value =
            when (event.keyCode) {
                KeyEvent.KEYCODE_MEDIA_PLAY -> false
                KeyEvent.KEYCODE_MEDIA_PAUSE -> !receiverMuted()
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
                KeyEvent.KEYCODE_HEADSETHOOK -> !receiverMuted()
                else -> return super.onMediaButtonEvent(intent)
            }
        // Only media-button Pause keys toggle mute; transport onPause remains idempotent.
        // Consume key-up/repeat as part of the same press; never toggle twice.
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
            log("MEDIA Key code=${event.keyCode} muted=${receiverMuted()} requestedMute=$value")
            muteReceiver(value)
        }
        return true
    }
}
