package dev.carpathian.sdr

import android.graphics.Bitmap
import dev.carpathian.sdr.core.decoders.*
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class DecodedImageReaderTest {
    @Test
    fun actualSavedPngRoundTripsDimensionsAndEveryPixelWithoutRecycling() = runBlocking {
        val store = DecodedStore.get(RuntimeEnvironment.getApplication())
        val pixels =
            IntArray(12) { i ->
                0xff000000.toInt() or ((i * 19) shl 16) or ((255 - i * 17) shl 8) or (i * 11)
            }
        val frame = ImageSnapshot("PD120", 4, 3, 3, pixels)
        val image =
            DecoderOutput.Image(
                frame,
                Disposition.COMPLETE,
                0,
                100,
                16000,
                "",
                DecoderClock(64000, 16000, 0),
            )
        store.save(DecoderView(image = image, origin = "WAV"))
        val saved = store.items.value.first()
        try {
            val result = DecodedImageReader.read { store.imageFile(saved.id) }
            assertTrue(result.toString(), result is DecodedImageLoad.Ready)
            val bitmap = (result as DecodedImageLoad.Ready).bitmap
            assertFalse(bitmap.isRecycled)
            assertEquals(4, bitmap.width)
            assertEquals(3, bitmap.height)
            for (y in 0..2) for (x in 0..3) assertEquals(pixels[y * 4 + x], bitmap.getPixel(x, y))
            val again = DecodedImageReader.read { store.imageFile(saved.id) }
            assertTrue(again is DecodedImageLoad.Ready)
            assertFalse(
                bitmap.isRecycled
            ) // a second load cannot invalidate the first render reference
            assertEquals(pixels[0], bitmap.getPixel(0, 0))
        } finally {
            store.trash(saved.id, true)
            store.purge(saved.id)
        }
    }

    @Test
    fun badMissingAndMetadataResolverFailuresBecomeReadableErrors() {
        val root = RuntimeEnvironment.getApplication().cacheDir
        assertTrue(
            DecodedImageReader.read { File(root, "missing-image.png") } is DecodedImageLoad.Failed
        )
        assertTrue(
            DecodedImageReader.read { error("invalid image metadata") } is DecodedImageLoad.Failed
        )
        val file = File(root, "broken.png")
        try {
            file.writeBytes("not a PNG".toByteArray())
            assertTrue(DecodedImageReader.read { file } is DecodedImageLoad.Failed)
            val bitmap = Bitmap.createBitmap(4, 3, Bitmap.Config.ARGB_8888)
            file.outputStream().use {
                assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
            val bytes = file.readBytes()
            file.writeBytes(bytes.copyOf(bytes.size - 12))
            val truncated = DecodedImageReader.read { file }
            assertTrue(truncated.toString(), truncated is DecodedImageLoad.Failed)
        } finally {
            file.delete()
        }
    }
}
