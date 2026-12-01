package dev.carpathian.sdr

import dev.carpathian.sdr.core.decoders.M17KeyProfile

internal object M17CryptoNative {
    init {
        System.loadLibrary("sdr_m17_speech")
    }

    external fun openPayload(
        profile: Int,
        key: ByteArray,
        lsf: ByteArray,
        fn: Int,
        payload: ByteArray,
    ): Boolean
}

/** Only M17Runtime's synchronized control/publish methods access these bytes. */
internal class M17SessionKey {
    var reference: String? = null
        private set

    var profile: M17KeyProfile? = null
        private set

    private var key: ByteArray? = null
    private var frequency = 0L
    private var source: String? = null

    fun clear() {
        key?.fill(0)
        key = null
        reference = null
        profile = null
        source = null
        frequency = 0
    }

    fun install(ref: String?, type: M17KeyProfile?, value: ByteArray?, hz: Long, owner: String?) {
        clear()
        reference = ref
        frequency = hz
        source = owner
        if (ref == null || type == null || value == null || !type.accepts(value)) return
        key = value.copyOf()
        profile = type
    }

    fun bind(owner: String, hz: Long) {
        if (reference == null) return
        if (frequency != hz || (source != null && source != owner)) clear() else source = owner
    }

    fun open(type: M17KeyProfile, lsf: ByteArray, fn: Int, payload: ByteArray): Boolean {
        val secret = key ?: return false
        return type == profile && M17CryptoNative.openPayload(type.number, secret, lsf, fn, payload)
    }
}
