package dev.carpathian.sdr.core

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * Independent bounded recorder. Only its worker touches history, files or callbacks. Source
 * producers copy into reusable blocks, never wait for disk or queue capacity.
 */
class SstvWavRecording(
    private val directory: File,
    private val changed: (State) -> Unit = {},
    private val canStart: () -> Boolean = { true },
) : AutoCloseable {
    data class State(
        val auto: Boolean = false,
        val available: Boolean = false,
        val recording: Boolean = false,
        val frames: Long = 0,
        val rate: Int = 64000,
        val preRollMillis: Long = 0,
        val message: String = "WAV ready",
    )

    private data class Context(
        val token: Long = 0,
        val epoch: Long = 0,
        val reason: String = "Source changed",
    )

    private class Audio {
        val pcm = FloatArray(2048)
        var count = 0
        var first = 0L
        var rate = 0
        var epoch = 0L
    }

    private data object Wake

    private class Barrier(
        val done: java.util.concurrent.CountDownLatch = java.util.concurrent.CountDownLatch(1)
    )

    private data class Command(val epoch: Long, val kind: Int, val first: Long = 0)

    private val context = AtomicReference(Context())
    private val fault = AtomicReference<String?>(null)
    private val free = ArrayBlockingQueue<Audio>(66).apply { repeat(66) { add(Audio()) } }
    private val queue = ArrayBlockingQueue<Any>(64)
    @Volatile private var closing = false
    @Volatile private var autoWanted = false
    private var state = State()
    private var epoch = -1L
    private var rate = 0
    private var history = FloatArray(0)
    private var end = 0L
    private var size = 0
    private var head = 0
    private var writer: PcmWavWriter? = null
    private var partial: File? = null
    private var destination: File? = null
    private var automatic = false
    private var pending: Command? = null
    private var reported = 0L
    private var fileFrameLimit = PcmWavWriter.MAX_FRAMES
    private val worker =
        thread(name = "zare-sstv-wav") {
            try {
                while (!closing || queue.isNotEmpty()) {
                    refresh()
                    val item = queue.take()
                    refresh() // Source may start during poll; retain its first block.
                    try {
                        when (item) {
                            Wake -> Unit
                            is Barrier -> item.done.countDown()
                            is Audio ->
                                if (item.epoch == epoch && context.get().epoch == epoch) audio(item)
                            is Command ->
                                if (item.epoch == epoch && context.get().epoch == epoch)
                                    control(item)
                        }
                    } catch (e: Exception) {
                        finish("Cannot record WAV: ${e.message}", discard = true)
                        clearHistory()
                        pending = null
                        publish("Cannot record WAV: ${e.message}")
                    } finally {
                        if (item is Audio) check(free.offer(item))
                    }
                }
            } finally {
                finish("Recorder closed")
            }
        }

    private fun refresh() {
        if (state.auto != autoWanted) {
            state = state.copy(auto = autoWanted)
            if (!autoWanted && pending?.kind == 3) pending = null
            publish(if (autoWanted) "Auto WAV armed · 1 s pre-roll" else "Auto WAV off")
        }
        val c = context.get()
        if (c.epoch != epoch) {
            val wasRecording = writer != null
            finish(c.reason, discard = fault.get() != null)
            clearHistory()
            pending = null
            epoch = c.epoch
            publish(if (wasRecording) state.message else c.reason)
        }
        fault.getAndSet(null)?.let {
            finish(it, discard = true)
            clearHistory()
            pending = null
            publish(it)
        }
    }

    private fun publish(message: String) {
        state = state.copy(recording = writer != null, message = message)
        changed(state)
    }

    fun begin(token: Long) {
        context.updateAndGet { Context(token, it.epoch + 1) }
        queue.offer(Wake)
    }

    fun boundary(token: Long, reason: String) {
        context.updateAndGet {
            if (it.token == token) it.copy(epoch = it.epoch + 1, reason = reason) else it
        }
        queue.offer(Wake)
    }

    fun end(token: Long) {
        // Ordered after final detection/frame commands, including those emitted at finite EOF.
        command(token, 5)
    }

    fun setAuto(enabled: Boolean) {
        autoWanted = enabled
        queue.offer(Wake)
    }

    fun startManual() {
        command(null, 1)
    }

    fun stop() {
        command(null, 2)
    }

    fun ticket(): Long = context.get().epoch

    fun detected(token: Long, sourceFirst: Long, ticket: Long = ticket()) {
        command(token, 3, first = sourceFirst, expectedEpoch = ticket)
    }

    fun frameEnded(token: Long, ticket: Long = ticket()) {
        command(token, 4, expectedEpoch = ticket)
    }

    private fun command(token: Long?, kind: Int, first: Long = 0, expectedEpoch: Long? = null) {
        val c = context.get()
        if (
            closing ||
                (token != null && token != c.token) ||
                (expectedEpoch != null && expectedEpoch != c.epoch)
        )
            return
        if (!queue.offer(Command(c.epoch, kind, first))) fail()
    }

    private fun fail() {
        fault.set("WAV discarded: audio queue overflow")
        context.updateAndGet { it.copy(epoch = it.epoch + 1, reason = "Audio queue overflow") }
    }

    fun offer(token: Long, pcm: FloatArray, count: Int, first: Long, sampleRate: Int) {
        val c = context.get()
        if (closing || c.token != token || count <= 0) return
        require(
            count <= pcm.size &&
                first >= 0 &&
                first <= Long.MAX_VALUE - count &&
                sampleRate in 8000..96000
        )
        var at = 0
        while (at < count) {
            val b =
                free.poll()
                    ?: run {
                        fail()
                        return
                    }
            b.count = minOf(2048, count - at)
            b.first = first + at
            b.rate = sampleRate
            b.epoch = c.epoch
            pcm.copyInto(b.pcm, startIndex = at, endIndex = at + b.count)
            if (!queue.offer(b)) {
                check(free.offer(b))
                fail()
                return
            }
            at += b.count
        }
    }

    private fun clearHistory() {
        size = 0
        head = 0
        end = 0
        rate = 0
        state = state.copy(available = false)
    }

    private fun control(c: Command) {
        when (c.kind) {
            1 ->
                if (writer == null) {
                    pending = c
                    if (rate != 0) start(c)
                }
            2 -> {
                pending = null
                finish("Stopped")
            }
            3 ->
                if (state.auto && autoWanted && writer == null) {
                    pending = c
                    if (rate != 0) start(c)
                }
            4 ->
                if (automatic) {
                    pending = null
                    finish("SSTV frame ended")
                }
            5 -> {
                pending = null
                finish("Source ended")
                clearHistory()
                publish(
                    if (state.message.startsWith("WAV saved")) state.message else "Source ended"
                )
            }
        }
    }

    private fun audio(b: Audio) {
        if (rate != b.rate || (size > 0 && end != b.first)) {
            if (rate != 0) {
                finish("PCM clock changed")
                pending = null
            }
            clearHistory()
            rate = b.rate
            history =
                FloatArray(
                    rate * 8
                ) // Detection/VIS/worker latency plus requested one-second pre-roll.
            end = b.first
        }
        val active = writer
        if (active != null) {
            if (active.frames + b.count > fileFrameLimit) finish("Recording size limit reached")
            else {
                active.write(b.pcm, b.count)
                state = state.copy(frames = active.frames)
                if (active.frames - reported >= rate) {
                    reported = active.frames
                    publish("Recording WAV")
                }
            }
        }
        repeat(b.count) { i ->
            history[head] = b.pcm[i]
            head = (head + 1) % history.size
        }
        size = minOf(history.size, size + b.count)
        end = b.first + b.count
        if (!state.available) {
            state = state.copy(available = true)
            publish("WAV ready")
        }
        pending?.let { start(it) }
    }

    @Suppress("UsableSpace")
    private fun start(c: Command) {
        if (context.get().token == 0L || !canStart()) {
            pending = null
            publish("WAV start unavailable")
            return
        }
        if (c.kind == 3 && c.first > end) return
        check(directory.isDirectory || directory.mkdirs()) { "Cannot create audio directory" }
        val available = directory.usableSpace
        check(available > 32_000_000) { "Less than 32 MB free storage" }
        fileFrameLimit =
            minOf(WavFile.maxFramesAt(rate), (available - 16_000_000 - 44) / 2)
        val name = "SSTV-${System.currentTimeMillis()}-${UUID.randomUUID()}.wav"
        destination = File(directory, name)
        partial = File(directory, "$name.partial")
        writer = PcmWavWriter(checkNotNull(partial), rate)
        automatic = c.kind == 3
        val from = if (automatic) maxOf(end - size, c.first - rate, 0) else end
        val pre = if (automatic) (c.first - from).coerceIn(0, rate.toLong()) * 1000 / rate else 0
        state = state.copy(frames = 0, rate = rate, preRollMillis = pre)
        reported = 0
        if (automatic) {
            val scratch = FloatArray(2048)
            var at = from
            while (at < end) {
                val n = minOf(2048L, end - at).toInt()
                val startIndex = Math.floorMod(head - (end - at).toInt(), history.size)
                repeat(n) { scratch[it] = history[(startIndex + it) % history.size] }
                checkNotNull(writer).write(scratch, n)
                at += n
            }
            state = state.copy(frames = checkNotNull(writer).frames)
        }
        pending = null
        publish(if (automatic) "Recording WAV · ${pre} ms pre-roll" else "Recording WAV")
    }

    private fun finish(reason: String, discard: Boolean = false) {
        val w = writer ?: return
        writer = null
        var message = "WAV discarded: $reason"
        try {
            w.use { if (!discard && w.frames > 0) w.finish() }
            if (!discard && w.frames > 0) {
                Files.move(
                    checkNotNull(partial).toPath(),
                    checkNotNull(destination).toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                )
                message = "WAV saved · ${w.frames / state.rate}s · $reason"
            }
        } catch (e: Exception) {
            message = "WAV discarded: ${e.message}"
        } finally {
            partial?.delete()
            partial = null
            destination = null
            automatic = false
        }
        publish(message)
    }

    fun awaitIdle(millis: Long = 5000): Boolean {
        val barrier = Barrier()
        return queue.offer(barrier) && barrier.done.await(millis, TimeUnit.MILLISECONDS)
    }

    override fun close() {
        closing = true
        queue.offer(Wake)
    }

    fun awaitClosed(millis: Long = 5000): Boolean {
        worker.join(millis)
        return !worker.isAlive
    }
}
