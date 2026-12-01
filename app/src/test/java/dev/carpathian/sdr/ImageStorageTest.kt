package dev.carpathian.sdr

import android.content.Context
import android.graphics.Bitmap
import dev.carpathian.sdr.core.decoders.*
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.util.UUID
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
class ImageStorageTest {
    private fun isolatedStore(context: Context): DecodedStore =
        DecodedStore::class
            .java
            .getDeclaredConstructor(Context::class.java)
            .apply { isAccessible = true }
            .newInstance(context)

    @Test
    fun sharedLimitCountsPngJpegAndTrashUntilPermanentDeletion() = runBlocking {
        val store = isolatedStore(RuntimeEnvironment.getApplication())
        val before = store.imageStorage().used
        val image =
            DecoderOutput.Image(
                ImageSnapshot("PD120", 4, 3, 3, IntArray(12) { 0xff0088cc.toInt() }),
                Disposition.COMPLETE,
                0,
                10,
                16000,
                "",
                DecoderClock(16000, 16000, 0),
            )
        store.save(DecoderView(image = image))
        val png = store.items.value.first()
        val id = UUID.randomUUID().toString()
        val bitmap = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
        val jpeg =
            ByteArrayOutputStream()
                .also { bitmap.compress(Bitmap.CompressFormat.JPEG, 85, it) }
                .toByteArray()
        bitmap.recycle()
        try {
            store.saveBalloon(id, jpeg, JSONObject().put("width", 16).put("height", 16)) { true }
            val after = before + store.imageFile(png.id).length() + jpeg.size
            assertEquals(after, store.imageStorage().used)
            store.trash(png.id, true)
            store.trash(id, true)
            assertEquals(after, store.imageStorage().used)
            store.purge(id)
            assertEquals(after - jpeg.size, store.imageStorage().used)
        } finally {
            store.trash(png.id, true)
            store.purge(png.id)
            if (store.imageFile(id).exists()) {
                store.trash(id, true)
                store.purge(id)
            }
        }
        assertEquals(before, store.imageStorage().used)
    }

    @Test
    fun fullSharedBudgetRejectsBothSavePathsWithoutLeavingFiles() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val prefs = app.getSharedPreferences("radio", 0)
        val old = prefs.all[ImageStoragePreferences.KEY] as? Int
        val store = isolatedStore(app)
        val root = store.imageFile(UUID.randomUUID().toString()).parentFile!!.apply { mkdirs() }
        val filler = File(root, "full-budget-${UUID.randomUUID()}.png")
        prefs.edit().putInt(ImageStoragePreferences.KEY, 256).commit()
        RandomAccessFile(filler, "rw").use { it.setLength(256L * 1024 * 1024) }
        assertEquals(256L * 1024 * 1024, store.imageStorage().budget)
        val before = root.list()!!.toSet()
        try {
            val image =
                DecoderOutput.Image(
                    ImageSnapshot("Robot36", 4, 3, 3, IntArray(12)),
                    Disposition.COMPLETE,
                    0,
                    10,
                    16000,
                    "",
                    DecoderClock(16000, 16000, 0),
                )
            assertTrue(runCatching { store.save(DecoderView(image = image)) }.isFailure)
            val bitmap = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
            val jpeg =
                ByteArrayOutputStream()
                    .also { bitmap.compress(Bitmap.CompressFormat.JPEG, 85, it) }
                    .toByteArray()
            bitmap.recycle()
            val result = runCatching {
                store.saveBalloon(
                    UUID.randomUUID().toString(),
                    jpeg,
                    JSONObject().put("width", 16).put("height", 16),
                ) {
                    true
                }
            }
            assertTrue(result.isFailure)
            assertTrue(result.exceptionOrNull()!!.message!!.contains("storage budget"))
            assertEquals(before, root.list()!!.toSet())
        } finally {
            filler.delete()
            prefs
                .edit()
                .apply {
                    if (old == null) remove(ImageStoragePreferences.KEY)
                    else putInt(ImageStoragePreferences.KEY, old)
                }
                .commit()
        }
    }

    @Test
    fun legacyCustomLimitAndChoicesRoundTripThroughBackups() {
        val prefs =
            RuntimeEnvironment.getApplication().getSharedPreferences("image-storage-test", 0)
        prefs.edit().clear().commit()
        assertEquals(2048, ImageStoragePreferences(prefs).budgetMiB())
        prefs.edit().putInt("balloonStorageMiB", 3072).commit()
        val settings = ImageStoragePreferences(prefs)
        assertEquals(3072, settings.budgetMiB())
        val custom =
            ConfigurationBackup(
                emptyList(),
                emptyList(),
                emptyList(),
                mapOf(ImageStoragePreferences.KEY to 3072),
                true,
            )
        assertEquals(
            3072,
            BackupFormat.decode(BackupFormat.encode(custom)).radio[ImageStoragePreferences.KEY],
        )
        for (gib in listOf(1, 2, 4, 8)) {
            settings.selectGiB(gib)
            assertEquals(gib * 1024, ImageStoragePreferences(prefs).budgetMiB())
            val backup = custom.copy(radio = mapOf(ImageStoragePreferences.KEY to gib * 1024))
            assertEquals(backup.radio, BackupFormat.decode(BackupFormat.encode(backup)).radio)
        }
    }

    @Test
    fun incrementalEncodingCannotCrossBudgetOrFreeSpaceReserve() {
        val output = ByteArrayOutputStream()
        val bounded = DecodedImageStorage(8, 16, 1024L * 1024 * 1024).boundedOutput(output)
        bounded.write(ByteArray(8))
        assertThrows(IllegalStateException::class.java) { bounded.write(1) }
        assertEquals(8, output.size())
        val reserve = DecodedImageStorage.RESERVE
        val tight = DecodedImageStorage(0, 1024, reserve + 2).boundedOutput(ByteArrayOutputStream())
        tight.write(ByteArray(2))
        assertThrows(IllegalStateException::class.java) { tight.write(1) }
    }
}
