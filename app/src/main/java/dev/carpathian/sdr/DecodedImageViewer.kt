package dev.carpathian.sdr

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import dev.carpathian.sdr.core.decoders.DecodedPng
import java.io.File
import java.nio.file.Files
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Give a viewer a read-only snapshot, never the mutable Library file or its directory. */
internal object DecodedImageViewer {
    suspend fun open(context: Context, resolve: () -> File) {
        val intent = withContext(Dispatchers.IO) { prepare(context, resolve()) }
        try {
            context.startActivity(intent)
        } catch (e: ActivityNotFoundException) {
            throw IllegalStateException(
                "No image viewer is installed. You can still export the image.",
                e,
            )
        }
    }

    internal fun prepare(context: Context, original: File): Intent {
        require(original.isFile && !Files.isSymbolicLink(original.toPath())) {
            "Saved image is missing or inaccessible"
        }
        require(original.length() in 1L..DecodedPng.MAX_BYTES.toLong()) {
            "Saved image is empty or too large"
        }
        val header =
            java.io.DataInputStream(original.inputStream()).use { input ->
                ByteArray(minOf(8L, original.length()).toInt()).also { input.readFully(it) }
            }
        val jpeg = header.size >= 2 && header[0] == 0xff.toByte() && header[1] == 0xd8.toByte()
        val png = header.contentEquals(byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 13, 10, 26, 10))
        require(jpeg || png) { "Saved image is not a PNG or JPEG" }
        val dir = File(context.cacheDir, "live-images")
        check(dir.isDirectory || dir.mkdirs()) { "Cannot prepare image for the viewer" }
        dir.listFiles()
            ?.filter { System.currentTimeMillis() - it.lastModified() > 86400000 }
            ?.forEach { it.delete() }
        val snapshot = File(dir, "view-${UUID.randomUUID()}.${if (jpeg) "jpg" else "png"}")
        try {
            original.inputStream().use { input ->
                snapshot.outputStream().use { output ->
                    val buffer = ByteArray(8192)
                    var total = 0L
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        total += count
                        require(total <= DecodedPng.MAX_BYTES) { "Saved image is too large" }
                        output.write(buffer, 0, count)
                    }
                }
            }
            val uri =
                FileProvider.getUriForFile(context, "${context.packageName}.liveimages", snapshot)
            return Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, if (jpeg) "image/jpeg" else "image/png")
                clipData = ClipData.newRawUri("Decoded image", uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        } catch (e: Exception) {
            snapshot.delete()
            throw e
        }
    }
}
