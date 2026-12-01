package dev.carpathian.sdr

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import kotlin.math.PI
import kotlin.math.sin

/**
 * Pitch-follows-level guidance tone. It is a separate app-local AudioTrack, so it never reaches
 * the receiver PCM path, WAV/SigMF recordings, decoders or spectrogram detection. The caller runs
 * it only while the receiver plays (running, unmuted, not suspended for audio focus) and the fox
 * hunt is visible; unplugging headphones turns it off.
 */
internal class FoxHuntTone(private val context: Context, private val onTurnOff: () -> Unit) {
    @Volatile private var targetHz = 0.0
    @Volatile private var thread: Thread? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val reportPlaybackFailure = Runnable { onTurnOff() }
    private var registered = false
    private val noisy =
        object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) {
                    stop()
                    onTurnOff()
                }
            }
        }

    /** [hz] = 0 keeps the track open but silent (no level, or a gap). */
    fun pitch(hz: Double) {
        targetHz = if (hz.isFinite() && hz > 0) hz else 0.0
    }

    @Synchronized
    fun start() {
        if (thread != null) return
        mainHandler.removeCallbacks(reportPlaybackFailure)
        if (!registered) {
            ContextCompat.registerReceiver(
                context,
                noisy,
                IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            registered = true
        }
        val worker = Thread({
            try {
                play()
            } catch (failure: RuntimeException) {
                Log.w("FoxHuntTone", "Tone playback stopped", failure)
            } finally {
                synchronized(this) {
                    // An explicit stop or a replacement worker already owns its UI state.
                    if (thread === Thread.currentThread()) {
                        stop()
                        mainHandler.post(reportPlaybackFailure)
                    }
                }
            }
        }, "FoxHuntTone")
        thread = worker
        worker.start()
    }

    @Synchronized
    fun stop() {
        mainHandler.removeCallbacks(reportPlaybackFailure)
        thread?.interrupt()
        thread = null
        if (registered) {
            runCatching { context.unregisterReceiver(noisy) }
            registered = false
        }
    }

    private fun play() {
        val rate = 24_000
        val frames = 480 // 20 ms
        val min =
            AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val track =
            runCatching {
                    AudioTrack.Builder()
                        .setAudioAttributes(
                            AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_MEDIA)
                                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                                .build()
                        )
                        .setAudioFormat(
                            AudioFormat.Builder()
                                .setSampleRate(rate)
                                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                                .build()
                        )
                        .setBufferSizeInBytes(maxOf(min, frames * 2 * 4))
                        .setTransferMode(AudioTrack.MODE_STREAM)
                        .build()
                }
                .getOrNull() ?: return
        val buffer = ShortArray(frames)
        var phase = 0.0
        var hz = 0.0
        var gain = 0.0
        try {
            track.play()
            while (thread === Thread.currentThread() && !Thread.currentThread().isInterrupted) {
                val target = targetHz
                for (i in 0 until frames) {
                    // Glide pitch and fade in/out so level steps never click; volume stays steady.
                    if (target > 0) {
                        hz = if (hz <= 0) target else hz + (target - hz) * 0.002
                    }
                    val wanted = if (target > 0) 0.25 else 0.0
                    gain += (wanted - gain) * 0.004
                    phase += 2 * PI * hz / rate
                    if (phase > 2 * PI) phase -= 2 * PI
                    buffer[i] = (sin(phase) * gain * Short.MAX_VALUE).toInt().toShort()
                }
                if (track.write(buffer, 0, frames) < 0) break
            }
        } finally {
            runCatching { track.pause() }
            runCatching { track.flush() }
            track.release()
        }
    }
}
