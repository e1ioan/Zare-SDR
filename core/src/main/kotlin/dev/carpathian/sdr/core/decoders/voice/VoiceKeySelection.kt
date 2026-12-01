package dev.carpathian.sdr.core.decoders.voice

/** Secret material stays private; all calls are serialized by the owning VoiceHost lock. */
internal class VoiceKeySelection {
    private var bytes: ByteArray? = null
    var keyId: Int? = null
        private set

    private var algorithm: Int? = null
    var channel: Long? = null
        private set

    var status = VoiceKeyStatus()
        private set

    fun clear() {
        bytes?.fill(0)
        bytes = null
        keyId = null
        algorithm = null
        channel = null
        status = VoiceKeyStatus()
    }

    fun load(spec: VoiceKeySpec, input: ByteArray) {
        clear()
        val state =
            when {
                (spec.algorithm !in 0..255 && spec.algorithm != VoiceKeySpec.MOTOROLA_BP) ||
                    (spec.algorithm == VoiceKeySpec.MOTOROLA_BP && spec.keyId != 0) ||
                    spec.keyId !in 0..255 ||
                    spec.channelHz <= 0 -> VoiceKeyLoadState.INVALID_ARGUMENT
                VoiceKeySpec.keyBytes(spec.algorithm) == 0 ->
                    VoiceKeyLoadState.UNSUPPORTED_ALGORITHM
                input.size != VoiceKeySpec.keyBytes(spec.algorithm) ->
                    VoiceKeyLoadState.INVALID_ARGUMENT
                else -> VoiceKeyLoadState.LOADED
            }
        if (state == VoiceKeyLoadState.LOADED) {
            bytes = input.copyOf()
            keyId = spec.keyId
            algorithm = spec.algorithm
            channel = spec.channelHz
        }
        status = VoiceKeyStatus(state, spec)
    }

    fun copyFor(channelHz: Long): Triple<Int, Int, ByteArray>? =
        if (channel == channelHz) bytes?.let { Triple(algorithm ?: -1, keyId ?: -1, it.copyOf()) }
        else null

    fun isKeyed(frame: VoiceFrame): Boolean =
        frame.call.privacy == VoicePrivacy.PROTECTED &&
            frame.call.decrypted &&
            (if (frame.call.bpKeyApplied) keyId == 0 else frame.call.keyId == keyId) &&
            frame.call.algorithm == algorithm &&
            bytes != null &&
            frame.source.channelHz == channel
}
