package dev.carpathian.sdr

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import androidx.core.content.FileProvider
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class DecodedImageViewerTest {
    @Before
    fun resetProviderRootsForRobolectricSandbox() {
        // AndroidX caches paths statically; Robolectric gives each test a new cacheDir.
        val field = FileProvider::class.java.getDeclaredField("sCache")
        field.isAccessible = true
        (field.get(null) as MutableMap<*, *>).clear()
    }

    @Test
    fun pngAndJpegOpenOriginalBytesWithReadOnlyContentGrants() {
        val context = RuntimeEnvironment.getApplication() as Context
        val fixtures =
            listOf(
                "png" to byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 13, 10, 26, 10, 1, 2),
                "jpeg" to byteArrayOf(0xff.toByte(), 0xd8.toByte(), 7, 8, 9),
            )
        fixtures.forEach { (mime, bytes) ->
            val original = File.createTempFile("original-", ".image", context.filesDir)
            try {
                original.writeBytes(bytes)
                val intent = DecodedImageViewer.prepare(context, original)
                assertEquals(Intent.ACTION_VIEW, intent.action)
                assertEquals("image/$mime", intent.type)
                assertEquals("content", intent.data!!.scheme)
                assertEquals("${context.packageName}.liveimages", intent.data!!.authority)
                assertEquals(intent.data, intent.clipData!!.getItemAt(0).uri)
                assertTrue(intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
                assertEquals(0, intent.flags and Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                assertNull(intent.component) // Android chooses the user's default viewer.
                original.delete() // Snapshot survives Library edits/Trash while viewer is open.
                val provider = FileProvider()
                val info =
                    context.packageManager.resolveContentProvider(intent.data!!.authority!!, 128)!!
                provider.attachInfo(context, info)
                provider.openFile(intent.data!!, "r").use { descriptor ->
                    android.os.ParcelFileDescriptor.AutoCloseInputStream(descriptor).use {
                        assertArrayEquals(bytes, it.readBytes())
                    }
                }
            } finally {
                original.delete()
            }
        }
    }

    @Test
    fun absentViewerReportsRecoverableError() = runBlocking {
        val app = RuntimeEnvironment.getApplication() as Context
        val context =
            object : ContextWrapper(app) {
                override fun startActivity(intent: Intent) {
                    throw ActivityNotFoundException()
                }
            }
        val original = File.createTempFile("original-", ".jpg", app.filesDir)
        try {
            original.writeBytes(byteArrayOf(0xff.toByte(), 0xd8.toByte(), 1))
            try {
                DecodedImageViewer.open(context) { original }
                fail("Missing viewer must report an error")
            } catch (e: IllegalStateException) {
                assertTrue(e.message!!.contains("No image viewer"))
                assertTrue(original.exists())
            }
        } finally {
            original.delete()
        }
    }
}
