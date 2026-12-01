package dev.carpathian.sdr.core.decoders.voice

/** Worker-only bounded request. Only codec fields and recovered clear bits are passed here. */
interface ExternalSpeechCodec {
    val generation: Long
    val available: Boolean

    /** Result rows: token, ordinal, outcome, 160 PCM values. Null invalidates the session. */
    fun process(fields: LongArray, bits: ByteArray): LongArray?
}
