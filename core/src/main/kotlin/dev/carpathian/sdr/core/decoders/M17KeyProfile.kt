package dev.carpathian.sdr.core.decoders

/** These IDs belong to the vault, never to DMR PI or an on-air key identifier. */
enum class M17KeyProfile(val number: Int, val byteCount: Int, val label: String) {
    SCRAMBLER_8(1, 1, "M17 scrambler · 8-bit"),
    SCRAMBLER_16(2, 2, "M17 scrambler · 16-bit"),
    SCRAMBLER_24(3, 3, "M17 scrambler · 24-bit"),
    AES_128(4, 16, "M17 AES · 128-bit"),
    AES_192(5, 24, "M17 AES · 192-bit"),
    AES_256(6, 32, "M17 AES · 256-bit");

    val vaultId
        get() = 0x4d00 + number

    fun accepts(key: ByteArray) =
        key.size == byteCount && (number > 3 || key.any { it != 0.toByte() })

    companion object {
        fun fromVault(id: Int) = entries.firstOrNull { it.vaultId == id }

        fun fromType(type: Int): M17KeyProfile? {
            val family = (type ushr 3) and 3
            val subtype = (type ushr 5) and 3
            if (type and 1 == 0 || type and 6 == 0 || family !in 1..2 || subtype == 3) return null
            return entries[(family - 1) * 3 + subtype]
        }
    }
}
