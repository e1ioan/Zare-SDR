package dev.carpathian.sdr.core.decoders

import java.util.zip.CRC32

data class DecodedPngInfo(val width: Int, val height: Int)

/**
 * Bounded saved-image validation, called on IO workers, never the PCM producer. Checks container
 * completeness/checksums and dimensions before bitmap allocation. Pixel-stream decoding remains the
 * platform codec's job.
 */
object DecodedPng {
    const val MAX_BYTES = 8_000_000
    private val signature = byteArrayOf(137.toByte(), 80, 78, 71, 13, 10, 26, 10)

    fun inspect(bytes: ByteArray): DecodedPngInfo {
        require(bytes.size in 57..MAX_BYTES) { "Saved PNG is empty, truncated or too large" }
        require(bytes.copyOfRange(0, 8).contentEquals(signature)) {
            "Saved file is not a PNG image"
        }
        fun u32(at: Int): Long {
            var value = 0L
            repeat(4) { value = (value shl 8) or (bytes[at + it].toLong() and 255) }
            return value
        }
        var at = 8
        var chunks = 0
        var info: DecodedPngInfo? = null
        var imageBytes = 0L
        while (at < bytes.size) {
            require(++chunks <= 4096 && bytes.size - at >= 12) { "Saved PNG has a truncated chunk" }
            val length = u32(at)
            require(length <= bytes.size - at - 12L) { "Saved PNG has a truncated chunk" }
            val size = length.toInt()
            val type = String(bytes, at + 4, 4, Charsets.US_ASCII)
            val crc = CRC32().also { it.update(bytes, at + 4, size + 4) }.value
            require(crc == u32(at + 8 + size)) { "Saved PNG checksum failed" }
            if (info == null)
                require(type == "IHDR" && size == 13) { "Saved PNG has no valid header" }
            when (type) {
                "IHDR" -> {
                    require(info == null && size == 13) {
                        "Saved PNG has duplicate/invalid headers"
                    }
                    val width = u32(at + 8)
                    val height = u32(at + 12)
                    require(
                        width in 1L..640L && height in 1L..ImageSnapshot.MAX_SCOPE_ROWS.toLong()
                    ) {
                        "Saved image dimensions are unsupported"
                    }
                    info = DecodedPngInfo(width.toInt(), height.toInt())
                }
                "IDAT" -> imageBytes += size
                "IEND" -> {
                    require(size == 0 && at + 12 == bytes.size && imageBytes > 0) {
                        "Saved PNG is incomplete"
                    }
                    return requireNotNull(info)
                }
            }
            at += 12 + size
        }
        throw IllegalArgumentException("Saved PNG is incomplete")
    }
}
