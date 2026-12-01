package dev.carpathian.sdr

import dev.carpathian.sdr.core.decoders.*
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

/**
 * Process/service-owned adapter. Only the matching source producer calls gap/offer/finish. Control
 * swaps handles; borrowed PCM never runs plugins, image encoding, Room or UI code.
 */
enum class DecoderWindow {
    HIDDEN,
    MINIMIZED,
    WINDOW,
    MAXIMIZED,
    DISMISSED,
}

data class DecoderView(
    val enabled: Boolean = false,
    val status: String = "SSTV stopped",
    val image: DecoderOutput.Image? = null,
    val origin: String = "",
    val sourcePath: String = "",
    val dropped: Long = 0,
    val evicted: Long = 0,
    val saved: String = "",
    val window: DecoderWindow = DecoderWindow.HIDDEN,
    val detectionId: Long = 0,
    val detectedMode: String = "",
    val progress: Float? = null,
    val detectedFirstTick: Long? = null,
    val mode: SstvMode = SstvMode.AUTO,
    val recoveryImage: DecoderOutput.Image? = null,
    val liveScope: Boolean = false,
    val recoveryOrigin: String = "",
    val recoverySourcePath: String = "",
) {
    val visibleOrigin
        get() = if (liveScope) recoveryOrigin else origin

    val visibleSourcePath
        get() = if (liveScope) recoverySourcePath else sourcePath

    val visibleImage
        get() = if (liveScope) recoveryImage else image
}

class DecoderCoordinator(private val plugin: (() -> PcmDecoder)? = null) : AutoCloseable {
    val recording = SstvRecordingController()
    private val host = DecoderHost()
    private val sequence = AtomicLong()

    private data class Binding(
        val token: Long,
        val handle: DecoderHost.Handle,
        val origin: String,
        val path: String,
        val segment: AtomicLong = AtomicLong(),
        val finishing: java.util.concurrent.atomic.AtomicBoolean =
            java.util.concurrent.atomic.AtomicBoolean(),
    )

    @Volatile private var binding: Binding? = null
    private var sourceToken = 0L
    private var origin = ""
    private var path = ""
    private val mutable = MutableStateFlow(DecoderView(liveScope = true))
    val state = mutable.asStateFlow()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    init {
        scope.launch {
            while (isActive) {
                delay(100)
                poll()
            }
        }
    }

    @Synchronized
    fun beginSource(name: String, file: String = ""): Long {
        cancelSource(sourceToken)
        sourceToken = sequence.incrementAndGet()
        origin = name
        path = file
        recording.begin(sourceToken)
        if (mutable.value.enabled) attach()
        return sourceToken
    }

    @Synchronized
    fun setEnabled(value: Boolean) {
        if (value == mutable.value.enabled) return
        recording.boundary(sourceToken, "SSTV selection changed")
        binding?.handle?.close()
        poll()
        binding = null
        mutable.update {
            it.copy(
                enabled = value,
                status = if (value) "SSTV waiting for source" else "SSTV stopped",
                window =
                    if (value && it.window == DecoderWindow.DISMISSED) DecoderWindow.HIDDEN
                    else it.window,
            )
        }
        if (value && sourceToken != 0L) attach()
    }

    private fun attach() {
        mutable.update {
            it.copy(
                recoveryImage = null,
                recoveryOrigin = "",
                recoverySourcePath = "",
                liveScope = true,
            )
        }
        try {
            binding =
                Binding(
                    sourceToken,
                    host.start(
                        plugin?.invoke()
                            ?: SstvDecoder(mutable.value.mode, ImageSnapshot.MAX_SCOPE_ROWS)
                    ),
                    origin,
                    path,
                )
            mutable.update { it.copy(status = "Listening for SSTV · ${it.mode.label}", saved = "") }
        } catch (e: Exception) {
            mutable.update { it.copy(status = "Decoder unavailable: ${e.message}") }
        }
    }

    fun wants(token: Long) = binding?.token == token

    fun offer(token: Long, pcm: FloatArray, count: Int, first: Long, rate: Int) {
        val b = binding ?: return
        if (b.token == token && count > 0) {
            recording.offer(token, pcm, count, first, rate)
            b.handle.offer(pcm, count, first, rate)
        }
    }

    fun gap(token: Long, reason: String) {
        val b = binding ?: return
        if (b.token != token) return
        b.segment
            .incrementAndGet() // Odd while resetting; poll must not publish across this boundary.
        recording.boundary(token, reason)
        b.handle.reset(reason)
        b.segment.incrementAndGet()
        mutable.update { v ->
            if (binding === b)
                v.copy(
                    status = reason,
                    recoveryImage = null,
                    image =
                        v.image?.let {
                            if (it.disposition == Disposition.PROGRESS)
                                it.copy(disposition = Disposition.PARTIAL, reason = reason)
                            else it
                        },
                )
            else v
        }
    }

    fun finish(token: Long) {
        val b = binding
        if (b?.token == token) {
            b.finishing.set(true)
            b.handle.finish()
        }
    }

    @Synchronized
    fun cancelSource(token: Long) {
        if (token != sourceToken) return
        binding?.handle?.close()
        poll()
        binding = null
        recording.end(token)
        sourceToken = 0L
        mutable.update {
            it.copy(status = "Source ended · ${if(it.enabled) "SSTV armed" else "SSTV stopped"}")
        }
    }

    @Synchronized
    private fun poll() {
        val b = binding ?: return
        val segment = b.segment.get()
        if (segment and 1L != 0L) return
        val recordingTicket = recording.ticket()
        fun current() = binding === b && b.segment.get() == segment
        for (event in b.handle.drainOutputs()) {
            if (!current()) return
            when (event) {
                is DecoderOutput.Status ->
                    mutable.update {
                        if (current())
                            it.copy(
                                status = event.message,
                                progress = event.progress ?: it.progress,
                            )
                        else it
                    }
                is DecoderOutput.Detected -> {
                    if (current()) LiveImagePopupOwner.ssdv.value = false
                    if (current()) recording.detected(b.token, event, recordingTicket)
                    mutable.update {
                        if (current())
                            it.copy(
                                status = "${event.mode} detected",
                                image = null,
                                origin = b.origin,
                                sourcePath = b.path,
                                saved = "",
                                progress = 0f,
                                detectedMode = event.mode,
                                detectionId = it.detectionId + 1,
                                window = LiveImageWindowPolicy.detected(it.window),
                                detectedFirstTick = event.firstTick,
                            )
                        else it
                    }
                }
                is DecoderOutput.Image -> {
                    if (
                        current() &&
                            event.kind == ImageKind.FRAME &&
                            event.disposition != Disposition.PROGRESS &&
                            (mutable.value.detectedFirstTick == null ||
                                event.firstTick == mutable.value.detectedFirstTick)
                    )
                        recording.frameEnded(b.token, recordingTicket)
                    mutable.update {
                        if (event.kind == ImageKind.RECOVERY_SCOPE)
                            return@update if (current())
                                it.copy(
                                    recoveryImage = event,
                                    recoveryOrigin = b.origin,
                                    recoverySourcePath = b.path,
                                )
                            else it
                        val label =
                            when (event.disposition) {
                                Disposition.PROGRESS -> "Receiving image"
                                Disposition.COMPLETE -> "Image complete"
                                Disposition.PARTIAL -> "Incomplete image"
                                Disposition.CANCELLED -> "Decoding cancelled"
                            }
                        if (
                            current() &&
                                (it.detectedFirstTick == null ||
                                    event.firstTick == it.detectedFirstTick)
                        )
                            it.copy(
                                image = event,
                                origin = b.origin,
                                sourcePath = b.path,
                                saved = "",
                                progress = event.frame.rows.toFloat() / event.frame.height,
                                status =
                                    "${event.frame.mode} · $label · ${event.frame.rows}/${event.frame.height} rows",
                            )
                        else it
                    }
                }
            }
        }
        if (b.finishing.get() && b.handle.terminated && b.finishing.compareAndSet(true, false))
            recording.end(b.token)
        mutable.update {
            it.copy(
                dropped = b.handle.droppedBlocks.get(),
                evicted = b.handle.evictedTerminalImages.get(),
                status =
                    b.handle.failure?.let { failure -> "Decoder failed: $failure" } ?: it.status,
            )
        }
    }

    @Synchronized
    override fun close() {
        binding?.handle?.close()
        binding = null
        sourceToken = 0
        recording.close()
        scope.cancel()
        host.close()
    }

    // Presentation only: these never touch source/worker/decoder lifetime.
    fun showScope(value: Boolean) {
        mutable.update { it.copy(liveScope = value) }
    }

    @Synchronized
    fun selectMode(mode: SstvMode) {
        if (mode == mutable.value.mode) return
        recording.boundary(sourceToken, "SSTV mode changed")
        binding?.handle?.close()
        binding = null
        mutable.update {
            it.copy(
                mode = mode,
                image = null,
                recoveryImage = null,
                liveScope = true,
                progress = null,
                detectedMode = "",
                detectedFirstTick = null,
                status = "Listening · ${mode.label}",
            )
        }
        if (mutable.value.enabled && sourceToken != 0L) attach()
    }

    fun showWindow() {
        LiveImagePopupOwner.ssdv.value = false
        mutable.update { it.copy(window = DecoderWindow.WINDOW) }
    }

    // Explicit reopen is available from the same Radio/Library SSTV action.
    @Synchronized
    fun openOrArm() {
        if (mutable.value.enabled) showWindow() else setEnabled(true)
    }

    // Dismiss retains the image for later save/reopen and never cancels reception.
    fun dismissWindow() {
        mutable.update { it.copy(window = DecoderWindow.DISMISSED) }
    }

    fun minimizeWindow() {
        mutable.update { it.copy(window = DecoderWindow.MINIMIZED) }
    }

    fun maximizeWindow() {
        mutable.update {
            it.copy(
                window =
                    if (it.window == DecoderWindow.MAXIMIZED) DecoderWindow.WINDOW
                    else DecoderWindow.MAXIMIZED
            )
        }
    }

    fun saved(message: String, forDetection: Long? = null) {
        mutable.update {
            if (forDetection == null || forDetection == it.detectionId) it.copy(saved = message)
            else it
        }
    }
}
