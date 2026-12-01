package dev.carpathian.sdr

import dev.carpathian.sdr.core.decoders.voice.VoiceKeySpec

/** Right-align the entered hex digits in the selected algorithm's key bytes. */
internal fun decodeDmrEditorKey(hex: String, algorithm: Int): ByteArray {
    if (algorithm == VoiceKeySpec.MOTOROLA_BP)
        return requireNotNull(parseMotorolaBasicKey(hex)).toKeyBytes()
    val byteCount = VaultKeyProfile.bytes(algorithm)
    require(hex.length in 1..(byteCount * 2))
    require(hex.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' })
    val leadingZeros = byteCount * 2 - hex.length
    // Treat absent leading digits as zero without creating a padded copy of the secret.
    return ByteArray(byteCount) { index ->
            val highIndex = index * 2 - leadingZeros
            val high = hex.getOrNull(highIndex)?.digitToInt(16) ?: 0
            val low = hex.getOrNull(highIndex + 1)?.digitToInt(16) ?: 0
            ((high shl 4) or low).toByte()
        }
        .also {
            if (!VaultKeyProfile.valid(algorithm, it)) {
                it.fill(0)
                throw IllegalArgumentException("Invalid key for the selected profile")
            }
        }
}
