package dev.carpathian.sdr

import dev.carpathian.sdr.core.decoders.voice.VoiceKeySpec

internal data class DmrSavedKey(
    val id: String,
    val name: String,
    val keyId: Int,
    val algorithm: Int = VoiceKeySpec.AES_256,
)

internal interface DmrKeyAccess {
    fun refresh()

    fun load(id: String): Pair<DmrSavedKey, ByteArray>
}
