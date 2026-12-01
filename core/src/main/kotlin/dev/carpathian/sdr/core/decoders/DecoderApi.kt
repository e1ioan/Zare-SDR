package dev.carpathian.sdr.core.decoders

import dev.carpathian.sdr.core.DecoderPlugin

/**
 * Additive compiled-in API proposal. v1 is unchanged. All methods except host.offer run on one
 * session worker. No Android, disk, speaker clock or UI dependency.
 */
interface PcmDecoder {
    val id: String
    val apiVersion: Int
        get() = 2

    val sampleRate: Int

    fun open(emit: (DecoderOutput) -> Unit): DecoderSession
}

interface DecoderSession : AutoCloseable {
    /** Borrowed decoder-rate PCM; index is an absolute tick of that rate. */
    fun process(pcm: FloatArray, count: Int, firstSample: Long)

    fun reset(clock: DecoderClock, reason: String)

    fun endOfInput() {}
}

data class DecoderClock(val sourceRate: Int, val decoderRate: Int, val sourceFirstSample: Long) {
    fun sourcePosition(decoderTick: Long): Double =
        decoderTick.toDouble() * sourceRate / decoderRate
}

sealed interface DecoderOutput {
    data class Status(val state: String, val message: String, val progress: Float? = null) :
        DecoderOutput

    data class Detected(
        val mode: String,
        val firstTick: Long,
        val clockRate: Int,
        val sourceClock: DecoderClock,
    ) : DecoderOutput

    data class Image(
        val frame: ImageSnapshot,
        val disposition: Disposition,
        val firstTick: Long,
        val lastTick: Long,
        val clockRate: Int,
        val reason: String = "",
        val sourceClock: DecoderClock,
        val kind: ImageKind = ImageKind.FRAME,
    ) : DecoderOutput
}

enum class ImageKind {
    FRAME,
    RECOVERY_SCOPE,
}

enum class SstvMode(val label: String, val recoveryName: String) {
    AUTO("Auto", "Auto"),
    ROBOT36("Robot36", "Robot 36 Color"),
    ROBOT72("Robot72", "Robot 72 Color"),
    PD120("PD120", "PD 120"),
    PD180("PD180", "PD 180"),
    MARTIN_M1("Martin M1", "Martin 1"),
    MARTIN_M2("Martin M2", "Martin 2"),
    SCOTTIE_S1("Scottie S1", "Scottie 1"),
    SCOTTIE_S2("Scottie S2", "Scottie 2"),
    PD50("PD50", "PD 50"),
    PD90("PD90", "PD 90"),
    SCOTTIE_DX("Scottie DX", "Scottie DX"),
    WRAASE_SC2_180("Wraase SC2-180", "Wraase SC2-180"),
}

enum class Disposition {
    PROGRESS,
    COMPLETE,
    PARTIAL,
    CANCELLED,
}

/** Immutable pixels. Frames stay bounded to 640×496; rolling scope history has its own factory. */
class ImageSnapshot
private constructor(
    val mode: String,
    val width: Int,
    val height: Int,
    val rows: Int,
    argb: IntArray,
    scope: Boolean,
) {
    constructor(
        mode: String,
        width: Int,
        height: Int,
        rows: Int,
        argb: IntArray,
    ) : this(mode, width, height, rows, argb, false)

    companion object {
        const val MAX_SCOPE_ROWS = dev.carpathian.sdr.core.decoders.robot36.Recovery.HISTORY_ROWS

        internal fun recoveryScope(mode: String, height: Int, argb: IntArray) =
            ImageSnapshot(mode, 640, height, height, argb, true)
    }

    private val pixels = argb.copyOf()

    init {
        require(
            width in 1..640 &&
                height in 1..(if (scope) MAX_SCOPE_ROWS else 496) &&
                rows in 0..height &&
                pixels.size == width * height
        )
    }

    fun copyPixels(): IntArray = pixels.copyOf()

    fun pixel(x: Int, y: Int): Int {
        require(x in 0 until width && y in 0 until height)
        return pixels[y * width + x]
    }
}

/** Migration bridge for existing compiled-in v1 plugins. Images require v2. */
class LegacyDecoderAdapter(private val legacy: DecoderPlugin) : PcmDecoder {
    init {
        require(legacy.apiVersion == 1)
    }

    override val id
        get() = legacy.id

    override val sampleRate
        get() = legacy.inputSampleRate

    override fun open(emit: (DecoderOutput) -> Unit): DecoderSession {
        val s =
            legacy.create { emit(DecoderOutput.Status(it.kind, it.text.take(500), it.progress)) }
        return object : DecoderSession {
            override fun process(pcm: FloatArray, count: Int, firstSample: Long) =
                s.process(pcm, count, firstSample)

            override fun reset(clock: DecoderClock, reason: String) = s.discontinuity(reason)

            override fun close() = s.close()
        }
    }
}
