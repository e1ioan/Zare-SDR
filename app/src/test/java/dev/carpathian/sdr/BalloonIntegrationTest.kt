package dev.carpathian.sdr

import android.graphics.Bitmap
import dev.carpathian.sdr.core.AssetKind
import dev.carpathian.sdr.library.recordingDecoderIds
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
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
class BalloonIntegrationTest {
    @Test
    fun galleryHasNoImageCountCap() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val root = java.io.File(context.filesDir, "decoded").apply { mkdirs() }
        val old =
            (0 until 256).map {
                java.io.File(root, "existing-$it.jpg").apply { writeBytes(byteArrayOf(1)) }
            }
        try {
            val bitmap = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
            val jpeg =
                ByteArrayOutputStream()
                    .also { bitmap.compress(Bitmap.CompressFormat.JPEG, 85, it) }
                    .toByteArray()
            val store = DecodedStore.get(context)
            val id = UUID.randomUUID().toString()
            store.saveBalloon(id, jpeg, JSONObject().put("width", 16).put("height", 16)) { true }
            assertArrayEquals(jpeg, store.imageFile(id).readBytes())
        } finally {
            old.forEach { it.delete() }
        }
    }

    @Test
    fun originalJpegPersistsReloadsAndUsesExistingTrash() = runBlocking {
        val store = DecodedStore.get(RuntimeEnvironment.getApplication())
        val bitmap = Bitmap.createBitmap(1920, 1440, Bitmap.Config.ARGB_8888)
        val bytes =
            ByteArrayOutputStream()
                .also { assertTrue(bitmap.compress(Bitmap.CompressFormat.JPEG, 85, it)) }
                .toByteArray()
        val id = UUID.randomUUID().toString()
        val metadata =
            JSONObject()
                .put("callsign", "ZARE")
                .put("imageId", 7)
                .put("disposition", "PARTIAL")
                .put("width", 1920)
                .put("height", 1440)
        store.saveBalloon(id, bytes, metadata) { true }
        store.saveBalloon(id, bytes, metadata) { true }
        store.refresh()
        assertEquals(1, store.items.value.count { it.id == id })
        val item = store.items.value.single { it.id == id }
        assertEquals("BALLOON", item.metadata.getString("decoder"))
        assertEquals("image/jpeg", item.metadata.getString("mimeType"))
        assertArrayEquals(bytes, store.imageFile(id).readBytes())
        val preview = DecodedImageReader.read { store.imageFile(id) }
        assertTrue(preview is DecodedImageLoad.Ready)
        assertTrue((preview as DecodedImageLoad.Ready).bitmap.width <= 1024)
        store.trash(id, true)
        store.trash(id, false)
        assertFalse(store.items.value.single { it.id == id }.trashed)
        store.trash(id, true)
        store.purge(id)
        assertFalse(store.items.value.any { it.id == id })
    }

    @Test
    fun invalidatedSaveCreatesNoAsset() = runBlocking {
        val store = DecodedStore.get(RuntimeEnvironment.getApplication())
        val id = UUID.randomUUID().toString()
        try {
            store.saveBalloon(id, byteArrayOf(-1, -40, -1, -39), JSONObject()) { false }
            fail()
        } catch (_: IllegalStateException) {}
        store.refresh()
        assertFalse(store.items.value.any { it.id == id })
    }

    @Test
    fun cancellationDuringWriteDoesNotCommitImage() = runBlocking {
        val store = DecodedStore.get(RuntimeEnvironment.getApplication())
        val bitmap = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888)
        val bytes =
            ByteArrayOutputStream()
                .also { bitmap.compress(Bitmap.CompressFormat.JPEG, 85, it) }
                .toByteArray()
        val id = UUID.randomUUID().toString()
        var checks = 0
        try {
            store.saveBalloon(id, bytes, JSONObject().put("width", 32).put("height", 32)) {
                ++checks < 2
            }
            fail("Stale write committed")
        } catch (_: IllegalStateException) {}
        store.refresh()
        assertFalse(store.items.value.any { it.id == id })
    }

    @Test
    fun existingVersionedPacketHostRejectsRawAndStaleWenetPublication() {
        val plugin = dev.carpathian.sdr.core.decoders.WenetPoolPlugin()
        assertEquals(4, plugin.apiVersion)
        assertFalse(plugin.accepts(2048000, 434000000))
        val host = dev.carpathian.sdr.core.decoders.IqPacketHost(plugin)
        host.beginSource("flight")
        host.setEnabled(true)
        val ticket = host.ticket()
        val report =
            dev.carpathian.sdr.core.decoders.WenetPacketReport(
                dev.carpathian.sdr.core.decoders.IqClock("flight", "flight-1", 2048000, 434000000),
                99,
                ByteArray(256),
            )
        val output = listOf(dev.carpathian.sdr.core.decoders.PacketOutput.Data(report))
        assertFalse(host.publishExternal("flight", ticket, output) { false })
        assertTrue(host.publishExternal("flight", ticket, output) { true })
        host.invalidate("Retuned")
        assertFalse(host.publishExternal("flight", ticket, output) { true })
        host.setEnabled(false)
        assertFalse(host.publishExternal("flight", host.ticket(), output) { true })
    }

    @Test
    fun telemetryValidatesLengthAndFixBeforeInterpreting() {
        val p = ByteArray(256)
        p[1] = 3
        p[3] = 7
        "Hi!".toByteArray().copyInto(p, 4)
        assertEquals("Text #7: Hi!", WenetTelemetry.text(p))
        p[1] = 255.toByte()
        assertNull(WenetTelemetry.text(p))
        val b = ByteBuffer.wrap(p).order(ByteOrder.BIG_ENDIAN)
        p[0] = 1
        b.putShort(1, 2200)
        b.putInt(3, 1000)
        b.putFloat(8, 41.0f)
        b.putFloat(12, -8.0f)
        b.putFloat(16, 1234f)
        p[33] = 3
        assertTrue(WenetTelemetry.text(p)!!.contains("41.0, -8.0"))
        b.putFloat(8, Float.NaN)
        assertEquals("GNSS · no valid fix", WenetTelemetry.text(p))
        p[0] = 90
        assertNull(WenetTelemetry.text(p))
    }

    @Test
    fun imageUiPublicationRejectsOldTicketsAfterControlChanges() {
        val host = BalloonHost()
        host.setEnabled(true)
        val old = host.ticket()
        assertTrue(host.updateCurrent(old, { true }) { it.copy(imageLabel = "current") })
        host.profile(1)
        assertFalse(host.updateCurrent(old, { true }) { it.copy(imageLabel = "stale") })
        val active = host.ticket()
        assertFalse(host.updateCurrent(active, { false }) { it.copy(imageLabel = "stale") })
        host.setEnabled(false)
        assertFalse(host.updateCurrent(active, { true }) { it.copy(imageLabel = "stale") })
        assertFalse(host.state.value.enabled)
        assertNotEquals("stale", host.state.value.imageLabel)
    }

    @Test
    fun rateBandwidthAndRecordingEligibilityAreExplicit() {
        assertTrue(balloonAccepts(2_048_000, 2_048_000, 0))
        assertTrue(balloonAccepts(2_000_000, 2_000_000, 0))
        assertTrue(balloonAccepts(3_000_000, 3_000_000, 100_000))
        assertFalse(balloonAccepts(256_000, 256_000, 0))
        assertFalse(balloonAccepts(2_000_000, 300_000, 0))
        assertFalse(balloonAccepts(2_000_000, 500_000, 100_000))
        assertTrue("BALLOON" in recordingDecoderIds(AssetKind.IQ))
        assertFalse("BALLOON" in recordingDecoderIds(AssetKind.AUDIO))
        val narrow =
            DecoderTuning(
                434_000_000L,
                1_024_000,
                dev.carpathian.sdr.core.DemodMode.NFM,
                balloonProfile = 1,
            )
        assertTrue(decoderSupports("BALLOON", narrow))
        assertFalse(decoderSupports("BALLOON", narrow.copy(balloonProfile = 0)))
        assertTrue(BackupFormat.supported("balloonProfileV1"))
    }
}
