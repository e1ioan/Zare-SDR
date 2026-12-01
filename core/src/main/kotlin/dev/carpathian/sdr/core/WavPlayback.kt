package dev.carpathian.sdr.core

import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.LockSupport
import kotlin.concurrent.thread

enum class WavPhase {
    IDLE,
    OPENING,
    PLAYING,
    PAUSED,
    STOPPING,
    FINISHED,
    ERROR,
}

data class WavPlaybackState(
    val phase: WavPhase = WavPhase.IDLE,
    val path: String = "",
    val positionMs: Long = 0,
    val durationMs: Long = 0,
    val sampleRate: Int = 0,
    val channels: Int = 0,
    val status: String = "No WAV playing",
) {
    val active
        get() =
            phase in listOf(WavPhase.OPENING, WavPhase.PLAYING, WavPhase.PAUSED, WavPhase.STOPPING)

    val name
        get() = RecordingTitles.fromFilename(File(path).name)
}

/**
 * Sink owns playback clock conversion. Nonblocking writes return accepted MONO frames; playedFrames
 * resets on flush. Only the playback worker accesses the sink.
 */
interface PcmPlaybackOutput : AutoCloseable {
    val playedFrames: Long
    val bufferFrames: Int

    fun write(pcm: FloatArray, offset: Int, count: Int): Int

    fun play()

    fun pause()

    fun flush()

    fun gain(value: Float)
}

interface PcmObserver {
    fun pcm(samples: FloatArray, count: Int, first: Long, rate: Int)

    fun gap(reason: String)

    fun end(natural: Boolean)
}

class WavPlayback(
    private val output: (Int) -> PcmPlaybackOutput,
    private val gain: () -> Float = { 1f },
    private val changed: (WavPlaybackState) -> Unit = {},
    private val log: (String) -> Unit = {},
    private val observe: (File) -> PcmObserver? = { null },
) {
    private class Session {
        val alive = AtomicBoolean(true)
        val paused = AtomicBoolean(false)
        val seek = AtomicLong(-1)
        @Volatile var reason = "Stopped"
    }

    @Volatile private var session: Session? = null
    @Volatile
    var state = WavPlaybackState()
        private set

    val pauseRequested
        get() = session?.paused?.get() == true

    private fun publish(value: WavPlaybackState) {
        state = value
        changed(value)
    }

    @Synchronized
    fun start(file: File) {
        check(session == null) { "Stop current WAV playback first" }
        val s = Session()
        session = s
        publish(WavPlaybackState(WavPhase.OPENING, file.absolutePath, status = "Opening WAV…"))
        thread(name = "zare-wav-playback") {
            var observer =
                try {
                    observe(file)
                } catch (e: Exception) {
                    log("Decoder observer disabled: ${e.message}")
                    null
                }
            fun notifyObserver(action: (PcmObserver) -> Unit) {
                val current = observer ?: return
                try {
                    action(current)
                } catch (e: Exception) {
                    observer = null
                    log("Decoder observer disabled: ${e.message}")
                    runCatching { current.end(false) }
                }
            }
            var finalPhase = WavPhase.IDLE
            var result = "Stopped"
            var atEnd = false
            try {
                WavPcmReader(file).use { reader ->
                    output(reader.info.sampleRate).use { sink ->
                        val info = reader.info
                        synchronized(this) {
                            publish(
                                state.copy(
                                    sampleRate = info.sampleRate,
                                    channels = info.channels,
                                    durationMs = info.durationMs,
                                )
                            )
                        }
                        val pcm = FloatArray(2048)
                        val zeros = FloatArray(2048)
                        var count = 0
                        var cursor = 0
                        var eof = false
                        var padding = 0
                        var base = 0L
                        var written = 0L
                        var head = 0L
                        var lastHead = 0L
                        var paused = false
                        var lastGain = gain().coerceIn(0f, 1f)
                        var advanced = System.nanoTime()
                        var report = 0L
                        sink.gain(lastGain)
                        sink.play()
                        log(
                            "WAV PLAY ${file.name} ${info.sampleRate}Hz ${info.channels}ch ${info.frames} frames"
                        )
                        while (s.alive.get()) {
                            val target = s.seek.getAndSet(-1)
                            if (target >= 0) {
                                notifyObserver { it.gap("WAV seek") }
                                sink.pause()
                                sink.flush()
                                reader.seekFrame(info.frameAtMillis(target))
                                base = reader.positionFrames
                                written = 0
                                head = 0
                                lastHead = 0
                                cursor = 0
                                count = 0
                                eof = false
                                padding = 0
                                paused = s.paused.get()
                                if (!paused) sink.play()
                                advanced = System.nanoTime()
                                report = 0
                            }
                            if (s.paused.get()) {
                                if (!paused) {
                                    sink.pause()
                                    paused = true
                                }
                                val pos =
                                    (base + sink.playedFrames.coerceIn(0, written)) * 1000 /
                                        info.sampleRate
                                synchronized(this) {
                                    if (
                                        s.alive.get() &&
                                            (state.phase != WavPhase.PAUSED ||
                                                state.positionMs != pos)
                                    )
                                        publish(
                                            state.copy(
                                                phase = WavPhase.PAUSED,
                                                positionMs = pos,
                                                status = "Paused",
                                            )
                                        )
                                }
                                LockSupport.parkNanos(20_000_000)
                                continue
                            }
                            val level = gain().coerceIn(0f, 1f)
                            if (level != lastGain) {
                                sink.gain(level)
                                lastGain = level
                            }
                            if (paused) {
                                sink.play()
                                paused = false
                                advanced = System.nanoTime()
                            }
                            head = sink.playedFrames.coerceIn(0, written)
                            val now = System.nanoTime()
                            if (head > lastHead) {
                                lastHead = head
                                advanced = now
                            }
                            if (now >= report) {
                                synchronized(this) {
                                    if (s.alive.get())
                                        publish(
                                            state.copy(
                                                phase = WavPhase.PLAYING,
                                                positionMs = (base + head) * 1000 / info.sampleRate,
                                                status = "Playing",
                                            )
                                        )
                                }
                                report = now + 250_000_000
                            }
                            if (cursor == count && !eof) {
                                val first = reader.positionFrames
                                count = reader.read(pcm)
                                cursor = 0
                                if (count > 0)
                                    notifyObserver { it.pcm(pcm, count, first, info.sampleRate) }
                                if (count == 0) {
                                    eof = true
                                    padding = sink.bufferFrames
                                }
                            }
                            if (eof && head >= written) {
                                atEnd = true
                                break
                            }
                            if (now - advanced > 2_000_000_000L)
                                error("WAV audio output stopped consuming samples")
                            val n =
                                when {
                                    cursor < count ->
                                        sink.write(pcm, cursor, count - cursor).also {
                                            require(it in 0..count - cursor) {
                                                "Invalid PCM sink write"
                                            }
                                            cursor += it
                                            written += it
                                        }
                                    // Prime short clips on sinks whose start threshold is a full
                                    // buffer.
                                    padding > 0 ->
                                        sink.write(zeros, 0, minOf(padding, zeros.size)).also {
                                            require(it in 0..minOf(padding, zeros.size))
                                            padding -= it
                                        }
                                    else -> 0
                                }
                            if (n == 0) LockSupport.parkNanos(2_000_000)
                        }
                        if (atEnd) {
                            finalPhase = WavPhase.FINISHED
                            result = "Playback complete"
                        } else result = s.reason
                    }
                }
            } catch (e: Exception) {
                finalPhase = WavPhase.ERROR
                result = "WAV playback failed: ${e.message}"
            } finally {
                notifyObserver { it.end(atEnd) }
                synchronized(this) {
                    if (session === s) {
                        session = null
                        publish(
                            state.copy(
                                phase = finalPhase,
                                status = result,
                                positionMs = if (atEnd) state.durationMs else state.positionMs,
                            )
                        )
                    }
                }
                log("WAV PLAY END $result")
            }
        }
    }

    @Synchronized
    fun pause() {
        session?.paused?.set(true)
    }

    @Synchronized
    fun clear() {
        if (session == null) publish(WavPlaybackState())
    }

    @Synchronized
    fun resume() {
        session?.paused?.set(false)
    }

    @Synchronized
    fun seek(ms: Long) {
        session?.seek?.set(ms.coerceIn(0, state.durationMs))
    }

    @Synchronized
    fun stop(reason: String = "Stopped") {
        session?.let {
            it.reason = reason
            it.alive.set(false)
            publish(state.copy(phase = WavPhase.STOPPING, status = "Stopping WAV…"))
        }
    }
}
