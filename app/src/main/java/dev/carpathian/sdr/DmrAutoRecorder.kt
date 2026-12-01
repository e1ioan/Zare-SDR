package dev.carpathian.sdr

import android.content.Context
import dev.carpathian.sdr.core.*
import dev.carpathian.sdr.core.decoders.voice.*
import java.io.File
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Exactly one call-event consumer. Acquisition only copies into a bounded nonblocking queue. */
internal class DmrAutoRecorder(
    context: Context,
    host: VoiceHost,
    private val drainEvents: () -> VoiceCallEventBatch = host::drainCallEvents,
    private val beforeInput: () -> Unit = {},
    private val canConfigure: () -> Boolean = { true },
) {
    private val prefs =
        context.applicationContext.getSharedPreferences("dmr-auto-iq", Context.MODE_PRIVATE)
    private val mutableMode = MutableStateFlow(prefs.getInt("mode", 0).coerceIn(0, 2))
    val mode = mutableMode.asStateFlow()
    private val mutableStatus = MutableStateFlow("Off")
    val status = mutableStatus.asStateFlow()

    private data class Control(
        val epoch: Int,
        val mode: Int,
        val reason: String,
        val invalidEpoch: Int = -1,
        val manual: Boolean = false,
        val manualToken: Int = 0,
    )

    private val control = AtomicReference(Control(0, mutableMode.value, "Stopped"))

    private data class Block(val epoch: Int, val input: DmrAutoCapture.Input)

    companion object {
        // About 200 ms of native 5.120 MS/s CS16 at the supported source block sizes.
        const val MAX_QUEUED_BYTES = 4L * 1024 * 1024
        const val MAX_QUEUED_BLOCKS = 256
    }

    private val queue = ArrayBlockingQueue<Block>(MAX_QUEUED_BLOCKS)
    private val queuedBytes = AtomicLong()
    internal val queuedInputBytes: Long
        get() = queuedBytes.get()

    private var workerEpoch = control.get().epoch
    @Volatile
    var recording = false
        private set

    private val engine =
        DmrAutoCapture(
            File(context.applicationContext.filesDir, "iq"),
            canPublish = ::claimPublication,
        ) {
            mutableStatus.value = it
            if (it.startsWith("Auto IQ stopped") && control.get().mode != 0) {
                fail(it.removePrefix("Auto IQ stopped: "))
            }
        }

    init {
        thread(name = "zare-dmr-auto-iq", isDaemon = true) {
            runCatching { engine.discardInterrupted() }
                .onFailure { fail("interrupted-file cleanup failed") }
            var generation = control.get().epoch
            workerEpoch = generation
            var applied = -1
            while (true) {
                try {
                    val b = queue.poll(40, TimeUnit.MILLISECONDS)
                    if (b != null) queuedBytes.addAndGet(-b.input.count.toLong())
                    if (b != null) beforeInput()
                    val current = control.get()
                    val value = current.mode
                    if (current.epoch != generation) {
                        engine.boundary(current.reason, current.invalidEpoch > generation)
                        generation = current.epoch
                        workerEpoch = generation
                    }
                    if (value != applied) {
                        engine.setMode(value)
                        applied = value
                        if (current.reason.startsWith("Auto IQ stopped"))
                            mutableStatus.value = current.reason
                    }
                    recording = engine.recording
                    // Handle invalidation before consuming terminal events or publishing a clip.
                    if (control.get().epoch != generation) continue
                    if (b != null) {
                        if (b.epoch != generation || value == 0 || current.manual) continue
                        engine.ingest(b.input, drainEvents())
                    } else engine.events(drainEvents())
                    recording = engine.recording
                } catch (_: Exception) {
                    engine.boundary("Auto IQ stopped: recorder error", true)
                    fail("recorder error")
                }
            }
        }
    }

    private fun claimPublication(): Boolean {
        while (true) {
            val snapshot = control.get()
            if (snapshot.invalidEpoch > workerEpoch) return false
            // Linearize publication against invalidation without blocking acquisition.
            if (control.compareAndSet(snapshot, snapshot)) return true
        }
    }

    internal fun reloadPreferences() {
        val value = prefs.getInt("mode", 0).coerceIn(0, 2)
        control.updateAndGet {
            it.copy(epoch = it.epoch + 1, mode = value, reason = "Configuration restored")
        }
        mutableMode.value = value
    }

    fun choose(value: Int) {
        if (!canConfigure()) return
        require(value in 0..2)
        control.updateAndGet {
            if (it.mode == value) it
            else it.copy(epoch = it.epoch + 1, mode = value, reason = "Mode changed")
        }
        mutableMode.value = value
        prefs.edit().putInt("mode", value).apply()
    }

    fun boundary(message: String, invalid: Boolean = false) {
        control.updateAndGet {
            it.copy(
                epoch = it.epoch + 1,
                reason =
                    if (it.mode == 0 && it.reason.startsWith("Auto IQ stopped")) it.reason
                    else message,
                invalidEpoch = if (invalid) it.epoch + 1 else it.invalidEpoch,
            )
        }
    }

    fun manualCapture(active: Boolean, token: Int? = null): Int =
        control
            .updateAndGet {
                if (!active && token != null && token != it.manualToken) it
                else
                    it.copy(
                        epoch = it.epoch + 1,
                        reason = if (active) "Manual IQ capture" else "Manual IQ ended",
                        manual = active,
                        manualToken = if (active) it.manualToken + 1 else it.manualToken,
                    )
            }
            .manualToken

    fun offer(
        block: BorrowedIqBlock,
        source: VoiceSource,
        config: RadioConfig,
        receiver: ReceiverSettings,
        hardware: String? = null,
        utcMillis: Long = System.currentTimeMillis(),
    ) {
        val current = control.get()
        if (current.mode == 0 || current.manual) return
        if (
            (block.format != SampleFormat.CU8 && block.format != SampleFormat.CS16_LE) ||
                block.complexCount !in 1..DmrAutoCapture.MAX_COMPLEX_PER_BLOCK
        ) {
            fail("invalid input")
            return
        }
        val count = block.byteCount
        val held = queuedBytes.addAndGet(count.toLong())
        if (held > MAX_QUEUED_BYTES) {
            queuedBytes.addAndGet(-count.toLong())
            fail("input byte budget exceeded")
            return
        }
        try {
            val b =
                Block(
                    current.epoch,
                    DmrAutoCapture.Input(
                        source,
                        config,
                        receiver,
                        block.firstComplexSample,
                        block.bytes.copyOf(count),
                        count,
                        utcMillis,
                        block.format,
                        block.discontinuity,
                        hardware,
                    ),
                )
            if (control.get() !== current || !queue.offer(b)) {
                queuedBytes.addAndGet(-count.toLong())
                if (control.get() === current) fail("input queue overflow")
            }
        } catch (error: Exception) {
            queuedBytes.addAndGet(-count.toLong())
            fail("input copy failed")
        }
    }

    private fun fail(cause: String) {
        control.updateAndGet {
            it.copy(
                epoch = it.epoch + 1,
                mode = 0,
                reason = "Auto IQ stopped: $cause",
                invalidEpoch = it.epoch + 1,
            )
        }
        mutableMode.value = 0
        prefs.edit().putInt("mode", 0).apply()
        mutableStatus.value = "Auto IQ stopped: $cause"
    }
}
