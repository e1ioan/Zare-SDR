package dev.carpathian.sdr

import dev.carpathian.sdr.core.decoders.M17KeyProfile
import dev.carpathian.sdr.core.decoders.voice.VoiceKeySpec

internal object VaultKeyProfile {
    fun bytes(id: Int) = M17KeyProfile.fromVault(id)?.byteCount ?: VoiceKeySpec.keyBytes(id)

    fun label(id: Int) = M17KeyProfile.fromVault(id)?.label ?: VoiceKeySpec.label(id)

    fun hasKeyId(id: Int) = M17KeyProfile.fromVault(id) == null && id != VoiceKeySpec.MOTOROLA_BP

    fun valid(id: Int, secret: ByteArray) =
        M17KeyProfile.fromVault(id)?.accepts(secret)
            ?: (secret.isNotEmpty() && secret.size == VoiceKeySpec.keyBytes(id))
}
