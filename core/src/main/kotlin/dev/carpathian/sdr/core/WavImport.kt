package dev.carpathian.sdr.core

import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption

object WavImport {
    /** Preserve exact bytes. Only a fully copied and validated file becomes visible. */
    fun copy(
        input: InputStream,
        destination: File,
        maxBytes: Long = WavFile.MAX_BYTES,
        checkActive: () -> Unit = {},
    ): WavInfo {
        require(maxBytes in 44..WavFile.MAX_BYTES)
        require(!destination.exists()) { "Destination already exists" }
        val partial = File(destination.parentFile, "${destination.name}.partial")
        try {
            partial.outputStream().use { out ->
                val bytes = ByteArray(32768)
                var total = 0L
                while (true) {
                    checkActive()
                    val n = input.read(bytes)
                    if (n < 0) break
                    if (n == 0) {
                        val one = input.read()
                        if (one < 0) break
                        require(++total <= maxBytes) { "WAV exceeds size/free-space budget" }
                        out.write(one)
                    } else {
                        total += n
                        require(total <= maxBytes) { "WAV exceeds size/free-space budget" }
                        out.write(bytes, 0, n)
                    }
                }
                out.fd.sync()
            }
            checkActive()
            val info = WavFile.inspect(partial)
            Files.move(partial.toPath(), destination.toPath(), StandardCopyOption.ATOMIC_MOVE)
            return info
        } finally {
            partial.delete()
        }
    }
}
