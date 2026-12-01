package dev.carpathian.sdr

import dev.carpathian.sdr.voice.CodecContractCheck

/** Host binding substitute. API 2 uses the actual plugin JNI and its ordered native session. */
internal object ExternalVoiceCodec {
    var apiVersion = 0
    val available
        get() = apiVersion != 0

    var generation = 1L
    var stale = false
    var requests = 0
    private var handle = 0L

    fun process(fields: LongArray, bits: ByteArray): LongArray? {
        check(apiVersion == 2)
        requests++
        if (handle == 0L) handle = CodecContractCheck.openNative()
        val result = CodecContractCheck.processNative(handle, fields, bits)
        if (stale) {
            generation++
            stale = false
        }
        return result
    }
}

internal object BuildConfig {
    var DMR_VOICE_ENABLED = false
}
