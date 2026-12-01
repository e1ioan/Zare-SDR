package dev.carpathian.sdr.core

/**
 * Versioned compile-time plugin contract. This is not a downloaded-code loader. Plugins run on
 * dedicated bounded workers; never acquisition/audio/UI threads. Host creates a session per
 * channel, signals gaps/retunes and closes sessions. PCM is fixed-rate, before playback gain and
 * adaptive resampling.
 */
interface DecoderPlugin {
    val id: String
    val apiVersion: Int
        get() = 1

    val inputSampleRate: Int

    fun create(emit: (DecoderEvent) -> Unit): Session

    interface Session : AutoCloseable {
        /** Borrowed mono samples: copy before returning if retained asynchronously. */
        fun process(pcm: FloatArray, count: Int, firstSample: Long)

        fun discontinuity(reason: String)
    }
}

data class DecoderEvent(
    val pluginId: String,
    val kind: String,
    val text: String,
    val progress: Float? = null,
)
