package dev.carpathian.sdr

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import dev.carpathian.sdr.core.decoders.DecodedPng
import java.io.File
import java.nio.file.Files

sealed interface DecodedImageLoad {
    data object Loading : DecodedImageLoad

    data class Ready(val bitmap: Bitmap) : DecodedImageLoad

    data class Failed(val message: String) : DecodedImageLoad
}

/**
 * IO-worker reader. Resolver failures (metadata/path), malformed PNG, excessive dimensions and
 * codec failure become displayable errors, never uncaught UI jobs. Ready bitmaps belong to the
 * render state; do not recycle them from an effect.
 */
object DecodedImageReader {
    fun read(resolve: () -> File): DecodedImageLoad =
        try {
            val file = resolve()
            require(file.isFile && !Files.isSymbolicLink(file.toPath())) {
                "Saved image is missing or inaccessible"
            }
            require(file.length() in 1L..DecodedPng.MAX_BYTES.toLong()) {
                "Saved image is empty or too large"
            }
            val bytes =
                file.inputStream().use { input ->
                    val output = java.io.ByteArrayOutputStream()
                    val block = ByteArray(8192)
                    while (true) {
                        val n = input.read(block)
                        if (n < 0) break
                        require(output.size() + n <= DecodedPng.MAX_BYTES) {
                            "Saved image is too large"
                        }
                        output.write(block, 0, n)
                    }
                    output.toByteArray()
                }
            val jpeg = bytes.size >= 2 && bytes[0] == 0xff.toByte() && bytes[1] == 0xd8.toByte()
            val options = BitmapFactory.Options()
            val pngInfo = if (jpeg) null else DecodedPng.inspect(bytes)
            if (jpeg) {
                options.inJustDecodeBounds = true
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
                require(options.outWidth in 1..4080 && options.outHeight in 1..4080) {
                    "Invalid SSDV image dimensions"
                }
                options.inSampleSize = 1
                while (
                    maxOf(options.outWidth, options.outHeight) / options.inSampleSize > 1024
                ) options.inSampleSize *= 2
                options.inJustDecodeBounds = false
            }
            val bitmap =
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
                    ?: error("Saved image pixels could not be decoded")
            if (pngInfo != null)
                require(bitmap.width == pngInfo.width && bitmap.height == pngInfo.height) {
                    "Saved PNG dimensions do not match its pixels"
                }
            DecodedImageLoad.Ready(bitmap)
        } catch (e: Exception) {
            DecodedImageLoad.Failed(
                "Cannot open saved image: ${e.message ?: e.javaClass.simpleName}".take(300)
            )
        } catch (_: OutOfMemoryError) {
            DecodedImageLoad.Failed(
                "Not enough memory to open this image. Close the image and try again."
            )
        }
}
