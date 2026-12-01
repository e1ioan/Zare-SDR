package dev.carpathian.sdr.library

import androidx.room.Room
import dev.carpathian.sdr.channels.*
import dev.carpathian.sdr.core.*
import java.io.*
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE)
class RecordingArchiveTest {
    private class Folder : RecordingFolder {
        val files = linkedMapOf<String, ByteArray>()

        override fun read(name: String) = files.getValue(name).inputStream()

        override fun write(name: String, mime: String, writer: (OutputStream) -> Unit): String {
            check(name !in files)
            ByteArrayOutputStream().use {
                writer(it)
                files[name] = it.toByteArray()
            }
            return name
        }
    }

    private class Install : Closeable {
        val root = Files.createTempDirectory("transfer-test").toFile()
        val db =
            Room.inMemoryDatabaseBuilder(
                    RuntimeEnvironment.getApplication(),
                    ChannelDatabase::class.java,
                )
                .allowMainThreadQueries()
                .build()
        val repo = LibraryRepository(root, db)
        val audio = File(root, "audio").also { it.mkdir() }
        val iq = File(root, "iq").also { it.mkdir() }

        override fun close() {
            db.close()
            root.deleteRecursively()
        }
    }

    private fun wav(f: File) =
        PcmWavWriter(f).use {
            it.write(FloatArray(64), 64)
            it.finish()
        }

    @Test
    fun transfersMetadataAndBytesAcrossInstallsAndRetriesSafely() = runBlocking {
        Install().use { a ->
            Install().use { b ->
                val channel =
                    ChannelEntity.of(Channel("b", "Beacon", 97400000, DemodMode.WFM, 200000))
                a.db.catalog().channel(channel)
                b.db.catalog().channel(channel)
                val name = "Zare-20261031-094200-000-97400000Hz-WFM-USB.wav"
                wav(File(a.audio, name))
                val sig = File(a.iq, "sample.sigmf")
                sig.outputStream().use { out ->
                    SigMfArchive.write(out, 1, SampleFormat.CS16_LE, 2_000_000, "RSP", "Zare") {
                        val bytes = byteArrayOf(1, 2, 3, 4)
                        it.write(
                            BorrowedIqBlock(bytes, bytes.size, SampleFormat.CS16_LE, 0),
                            438475000,
                        )
                    }
                }
                DataOutputStream(File(a.root, "reference.asdriq").outputStream()).use {
                    ReferenceIq.writeHeader(
                        it,
                        IqMetadata(RadioConfig(437625000), 12345, 100, false),
                    )
                    it.write(ByteArray(200))
                }
                a.repo.refresh()
                val w = a.db.library().all().single { it.type == "AUDIO" }
                val s = a.db.library().all().single { it.path.endsWith("sigmf") }
                a.repo.edit(w.id, "Radio Porto", "My notes", "b")
                a.repo.trash(s.id)
                val folder = Folder()
                assertEquals(3, a.repo.exportAll(folder))
                assertEquals("zare-recordings.json", folder.files.keys.last())
                wav(File(b.audio, name))
                b.repo.refresh()
                assertEquals(RecordingArchive.Result(3, 0), b.repo.importAll(folder))
                b.repo.refresh()
                val restored = b.db.library().get(w.id)!!
                assertEquals("Radio Porto", restored.title)
                assertEquals("My notes", restored.notes)
                assertEquals("b", restored.channelId)
                assertNotEquals(w.path, restored.path)
                assertEquals(w.freqHz, restored.freqHz)
                assertEquals(w.startedAt, restored.startedAt)
                assertArrayEquals(
                    File(a.root, w.path).readBytes(),
                    b.repo.playable(w.id).readBytes(),
                )
                assertNotNull(b.db.library().get(s.id)?.deletedAt)
                b.repo.restore(s.id)
                assertArrayEquals(sig.readBytes(), b.repo.playable(s.id).readBytes())
                assertEquals(RecordingArchive.Result(0, 3), b.repo.importAll(folder))
                assertEquals(4, b.db.library().all().size)
                val bad = Folder().apply { files.putAll(folder.files) }
                bad.files[bad.files.keys.first { it.endsWith(".wav") }] = byteArrayOf(9)
                Install().use { fresh ->
                    assertTrue(runCatching { fresh.repo.importAll(bad) }.isFailure)
                    assertTrue(fresh.db.library().all().isEmpty())
                    assertTrue(fresh.audio.list().isNullOrEmpty())
                    assertEquals(3, fresh.repo.importAll(folder).added)
                    assertNull(fresh.db.library().get(w.id)?.channelId)
                }
                val meta =
                    JSONObject(folder.files.getValue("zare-recordings.json").decodeToString())
                meta.getJSONArray("recordings").getJSONObject(0).put("name", "../unsafe.wav")
                folder.files["zare-recordings.json"] = meta.toString().encodeToByteArray()
                assertTrue(runCatching { b.repo.importAll(folder) }.isFailure)
            }
        }
    }

    @Test
    fun interruptedMoveIsRolledBackBeforeIndexing() = runBlocking {
        Install().use { app ->
            val dest = File(app.audio, "unfinished.wav")
            wav(dest)
            val stage = File(app.root, ".recording-import").also { it.mkdir() }
            val entry =
                JSONObject()
                    .put("id", "new")
                    .put("temp", "0.wav")
                    .put("path", "audio/unfinished.wav")
            File(stage, "pending.json").writeText(JSONArray().put(entry).toString())
            app.repo.refresh()
            assertFalse(dest.exists())
            assertFalse(stage.exists())
            assertTrue(app.db.library().all().isEmpty())
        }
    }
}
