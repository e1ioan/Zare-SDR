package dev.carpathian.sdr

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.annotation.RequiresApi

internal const val MIX_LIVE_RADIO = "mixLiveRadioV1"

/** The playback service makes all calls on the main thread. */
class AudioFocusGate(
    private val context: Context,
    private val onTemporaryChange: (Boolean) -> Unit = {},
    private val onLost: (String) -> Unit,
) {
    private val manager = context.getSystemService(AudioManager::class.java)
    private var request: AudioFocusRequest? = null
    private var removeModeListener: (() -> Unit)? = null
    var mixing = false
        private set

    var outputSuspended = false
        private set

    fun acquire(mixLive: Boolean = false): Boolean {
        if (mixLive) {
            abandonFocus()
            if (!mixing) {
                mixing = true
                if (Build.VERSION.SDK_INT >= 31) removeModeListener = watchMode()
            }
            refreshCallMode()
            return true
        }
        if (request != null) return !outputSuspended

        // Give each request its own listener. Android may deliver a queued loss after a new start.
        lateinit var next: AudioFocusRequest
        next =
            AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build()
                )
                .setWillPauseWhenDucked(false)
                .setOnAudioFocusChangeListener(
                    { change -> if (request === next) focusChanged(change) },
                    Handler(Looper.getMainLooper()),
                )
                .build()
        if (manager.requestAudioFocus(next) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) return false
        request = next
        leaveMixing()
        suspendOutput(false)
        return true
    }

    private fun focusChanged(change: Int) {
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> suspendOutput(true)
            AudioManager.AUDIOFOCUS_GAIN -> suspendOutput(false)
            AudioManager.AUDIOFOCUS_LOSS -> {
                release()
                onLost("Audio focus lost; press Start to resume")
            }
        // Android handles ordinary notification ducking.
        }
    }

    private fun suspendOutput(value: Boolean) {
        if (outputSuspended == value) return
        outputSuspended = value
        onTemporaryChange(value)
    }

    @RequiresApi(31)
    private fun watchMode(): () -> Unit {
        val listener = AudioManager.OnModeChangedListener { refreshCallMode() }
        manager.addOnModeChangedListener(context.mainExecutor, listener)
        return { manager.removeOnModeChangedListener(listener) }
    }

    /** Also called by the existing service tick on platforms without an audio mode callback. */
    fun refreshCallMode() {
        if (mixing) suspendOutput(manager.mode != AudioManager.MODE_NORMAL)
    }

    private fun abandonFocus() {
        val held = request ?: return
        request = null
        manager.abandonAudioFocusRequest(held)
    }

    private fun leaveMixing() {
        mixing = false
        removeModeListener?.invoke()
        removeModeListener = null
    }

    fun release() {
        abandonFocus()
        leaveMixing()
        // Explicit Stop or WAV pause must never resume playback through the focus callback.
        outputSuspended = false
    }

    fun close() = release()
}
