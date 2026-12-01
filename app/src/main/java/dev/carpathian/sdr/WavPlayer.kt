package dev.carpathian.sdr

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import dev.carpathian.sdr.core.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Android output adapter only. File reading/control/timing stay in portable WavPlayback. */
class WavPlayer(
    gain: () -> Float,
    log: (String) -> Unit,
    decoders: DecoderCoordinator,
    packets: PacketCoordinator,
    acars: AcarsCoordinator,
) {
    private val mutable = MutableStateFlow(WavPlaybackState())
    val state = mutable.asStateFlow()
    private val playback =
        WavPlayback(
            ::TrackOutput,
            gain,
            { mutable.value = it },
            log,
            observe = { file ->
                val token = decoders.beginSource("WAV", file.absolutePath)
                val packetSource = "wav-$token"
                packets.host.beginSource(packetSource)
                acars.beginPcmSource(packetSource)
                object : PcmObserver {
                    override fun pcm(samples: FloatArray, count: Int, first: Long, rate: Int) {
                        val acarsTicket = acars.host.ticket()
                        decoders.offer(token, samples, count, first, rate)
                        var position = 0
                        while (position < count) {
                            val length = minOf(8192, count - position)
                            acars.host.offer(
                                packetSource,
                                acarsTicket,
                                samples.copyOfRange(position, position + length),
                                length,
                                first + position,
                                rate,
                            )
                            position += length
                        }
                        packets.host.offer(
                            packetSource,
                            packets.host.ticket(),
                            samples,
                            count,
                            first,
                            rate,
                        )
                    }

                    override fun gap(reason: String) {
                        decoders.gap(token, reason)
                        packets.host.gap(packetSource, reason)
                        acars.host.gap(packetSource, reason)
                    }

                    override fun end(natural: Boolean) {
                        packets.host.endSource(packetSource, natural)
                        acars.host.endSource(packetSource, natural)
                        if (natural) decoders.finish(token) else decoders.cancelSource(token)
                    }
                }
            },
        )
    val pauseRequested
        get() = playback.pauseRequested

    fun start(file: java.io.File) = playback.start(file)

    fun clear() = playback.clear()

    fun pause() = playback.pause()

    fun resume() = playback.resume()

    fun seek(ms: Long) = playback.seek(ms)

    fun stop(reason: String = "Stopped") = playback.stop(reason)

    private class TrackOutput(private val rate: Int) : PcmPlaybackOutput {
        private var playing = false
        private var volume = 1f
        private var accepted = 0L
        private var routeBase = 0L
        private var track: AudioTrack = createTrack()

        private fun createTrack(): AudioTrack {
            val minimum =
                AudioTrack.getMinBufferSize(
                    rate,
                    AudioFormat.CHANNEL_OUT_MONO,
                    AudioFormat.ENCODING_PCM_FLOAT,
                )
            require(minimum > 0) { "Audio output does not accept $rate Hz mono PCM" }
            val result =
                AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                            .setSampleRate(rate)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build()
                    )
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .setBufferSizeInBytes(maxOf(minimum, rate / 10 * 4))
                    .build()
            if (result.state != AudioTrack.STATE_INITIALIZED) {
                result.release()
                error("Cannot open WAV audio output")
            }
            return result
        }

        override val playedFrames
            get() = routeBase + (track.playbackHeadPosition.toLong() and 0xffffffffL)

        override val bufferFrames
            get() = track.bufferSizeInFrames

        override fun write(pcm: FloatArray, offset: Int, count: Int): Int {
            val n = track.write(pcm, offset, count, AudioTrack.WRITE_NON_BLOCKING)
            if (n == AudioTrack.ERROR_DEAD_OBJECT) {
                // Worker-owned output replacement; decoder/file position is not restarted.
                track.release()
                track = createTrack()
                routeBase = accepted
                track.setVolume(volume)
                if (playing) track.play()
                return 0 // retry the unaccepted samples on the next worker iteration
            }
            check(n >= 0) { "WAV output error $n" }
            accepted += n
            return n
        }

        override fun play() {
            track.play()
            playing = true
        }

        override fun pause() {
            playing = false
            track.pause()
        }

        override fun flush() {
            track.flush()
            routeBase = 0
            accepted = 0
        }

        override fun gain(value: Float) {
            volume = value
            check(track.setVolume(value) == AudioTrack.SUCCESS) { "Cannot set WAV playback volume" }
        }

        override fun close() {
            try {
                track.pause()
                track.flush()
            } finally {
                track.release()
            }
        }
    }
}
