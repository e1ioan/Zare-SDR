package dev.carpathian.sdr

import dev.carpathian.sdr.core.decoders.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class MartinScottieStoreTest {
    @Test
    fun allRgbModesUseSharedPngMetadataAndSafeViewer() = runBlocking {
        val store = DecodedStore.get(RuntimeEnvironment.getApplication())
        for (mode in
            listOf(
                SstvMode.MARTIN_M1,
                SstvMode.MARTIN_M2,
                SstvMode.SCOTTIE_S1,
                SstvMode.SCOTTIE_S2,
            )) {
            val frame =
                ImageSnapshot(mode.label, 320, 256, 256, IntArray(320 * 256) { 0xff40b080.toInt() })
            val image =
                DecoderOutput.Image(
                    frame,
                    Disposition.COMPLETE,
                    100,
                    20000,
                    16000,
                    sourceClock = DecoderClock(64000, 16000, 400),
                )
            store.save(DecoderView(image = image, origin = "Radio"))
            val saved = store.items.value.first { it.metadata.optString("mode") == mode.label }
            assertEquals("COMPLETE", saved.metadata.getString("disposition"))
            assertEquals(256, saved.metadata.getInt("validRows"))
            assertTrue(store.imageFile(saved.id).name.contains(mode.label.replace(' ', '_')))
            val read = DecodedImageReader.read { store.imageFile(saved.id) }
            assertTrue(read is DecodedImageLoad.Ready)
            val bitmap = (read as DecodedImageLoad.Ready).bitmap
            assertEquals(320, bitmap.width)
            assertEquals(256, bitmap.height)
            store.trash(saved.id, true)
            store.purge(saved.id)
        }
    }
}
