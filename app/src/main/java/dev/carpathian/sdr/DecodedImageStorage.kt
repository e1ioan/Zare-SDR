package dev.carpathian.sdr

/** Includes trashed images; freeing space is always an explicit user action. */
internal data class DecodedImageStorage(val used: Long, val budget: Long, val free: Long) {
    /** Check encoded bytes before each write, keeping the same reserve during PNG encoding. */
    fun boundedOutput(output: java.io.OutputStream): java.io.OutputStream {
        requireRoom(0)
        return object : java.io.OutputStream() {
            private var written = 0L

            private fun admit(count: Int) {
                require(written + count <= dev.carpathian.sdr.core.decoders.DecodedPng.MAX_BYTES) {
                    "Saved PNG is too large"
                }
                requireRoom(written + count)
            }

            override fun write(value: Int) {
                admit(1)
                output.write(value)
                written++
            }

            override fun write(bytes: ByteArray, offset: Int, length: Int) {
                admit(length)
                output.write(bytes, offset, length)
                written += length
            }
        }
    }

    fun requireRoom(bytes: Long) {
        check(bytes >= 0 && used <= budget - bytes) {
            "Decoded-image storage budget reached; increase it or permanently delete unwanted images"
        }
        check(free >= RESERVE + bytes) { "Device storage low; keep at least 256 MiB free" }
    }

    val warning: String
        get() =
            when {
                free < RESERVE + 64L * 1024 * 1024 -> "Device storage nearly full"
                used >= budget * 85 / 100 -> "Decoded-image storage above 85% of budget"
                else -> ""
            }

    companion object {
        const val RESERVE = 256L * 1024 * 1024
    }
}
