package dev.carpathian.sdr

import dev.carpathian.sdr.core.decoders.*
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class DecodedStoreTest {
    @Test
    fun explicitSaveKeepsImageDispositionClockAndEditableTrashMetadata() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val store = DecodedStore.get(context)
        val frame = ImageSnapshot("PD120", 4, 3, 2, IntArray(12) { 0xff0088cc.toInt() })
        val image =
            DecoderOutput.Image(
                frame,
                Disposition.PARTIAL,
                170,
                340,
                16000,
                "Retune",
                DecoderClock(64000, 16000, 512),
            )
        store.save(DecoderView(image = image, origin = "USB"))
        val saved = store.items.value.first()
        assertTrue(store.imageFile(saved.id).length() > 0)
        assertEquals("PARTIAL", saved.metadata.getString("disposition"))
        assertEquals(2, saved.metadata.getInt("validRows"))
        assertEquals(512, saved.metadata.getInt("sourceFirstSample"))
        assertEquals(170, saved.metadata.getInt("firstTick"))
        assertFalse(saved.metadata.has("freqHz"))
        assertFalse(saved.metadata.has("satelliteId"))
        store.edit(saved.id, "UMKA test", "partial sync")
        store.refresh()
        assertEquals("UMKA test", store.items.value.first { it.id == saved.id }.title)
        store.trash(saved.id, true)
        assertTrue(store.items.value.first { it.id == saved.id }.trashed)
        store.trash(saved.id, false)
        assertFalse(store.items.value.first { it.id == saved.id }.trashed)
        store.trash(saved.id, true)
        store.purge(saved.id)
        assertFalse(store.imageFile(saved.id).exists())
        assertFalse(store.items.value.any { it.id == saved.id })
    }

    @Test
    fun pd180UsesSameStorageWithDetectedModeInFilenameAndMetadata() = runBlocking {
        val store = DecodedStore.get(RuntimeEnvironment.getApplication())
        val frame = ImageSnapshot("PD180", 4, 3, 3, IntArray(12) { 0xff0088cc.toInt() })
        val image =
            DecoderOutput.Image(
                frame,
                Disposition.COMPLETE,
                170,
                340,
                16000,
                "",
                DecoderClock(44100, 16000, 0),
            )
        store.save(DecoderView(image = image, origin = "WAV", detectedMode = "PD180"))
        val saved = store.items.value.first { it.metadata.getString("mode") == "PD180" }
        try {
            assertTrue(store.imageFile(saved.id).name.contains("-PD180-COMPLETE-"))
            assertEquals("PD180", saved.metadata.getString("mode"))
            assertEquals("COMPLETE", saved.metadata.getString("disposition"))
            assertTrue(store.imageFile(saved.id).length() > 0)
            store.refresh()
            assertTrue(store.items.value.any { it.id == saved.id })
        } finally {
            store.trash(saved.id, true)
            store.purge(saved.id)
        }
    }
}
