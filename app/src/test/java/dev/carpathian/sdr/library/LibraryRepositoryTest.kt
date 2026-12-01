package dev.carpathian.sdr.library

import androidx.room.Room
import dev.carpathian.sdr.channels.*
import dev.carpathian.sdr.core.*
import dev.carpathian.sdr.openRecordedIq
import java.io.*
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class LibraryRepositoryTest {
    private lateinit var db: ChannelDatabase
    private lateinit var root: File
    private lateinit var repo: LibraryRepository
    private var protect = false

    @Before
    fun setup() {
        root = Files.createTempDirectory("library-db").toFile()
        File(root, "audio").mkdirs()
        File(root, "iq").mkdirs()
        db =
            Room.inMemoryDatabaseBuilder(
                    RuntimeEnvironment.getApplication(),
                    ChannelDatabase::class.java,
                )
                .allowMainThreadQueries()
                .build()
        repo = LibraryRepository(root, db) { protect }
    }

    @After
    fun close() {
        db.close()
        root.deleteRecursively()
    }

    private fun wav(name: String = "Zare-20261031-094200-000-97400000Hz-WFM-USB.wav"): File =
        File(root, "audio/$name").also { f ->
            PcmWavWriter(f).use {
                it.write(FloatArray(640), 640)
                it.finish()
            }
        }

    @Test
    fun reconciliationIndexesExistingFilesAndKeepsEditsAcrossRefresh() = runBlocking {
        val channel = Channel("c", "Radio Comercial", 97400000, DemodMode.WFM, 200000)
        val channels = ChannelRepository(db)
        channels.initialize(emptyList(), null, null)
        channels.save(channel, emptySet())
        val file = wav()
        val bytes = file.readBytes()
        repo.refresh()
        val first = db.library().all().single()
        assertEquals("Radio Comercial", first.title)
        assertEquals("c", first.channelId)
        assertEquals(97400000L, first.freqHz)
        repo.edit(first.id, "News", "My note", null)
        repo.refresh()
        val second = db.library().all().single()
        assertEquals(first.id, second.id)
        assertEquals("News", second.title)
        assertEquals("My note", second.notes)
        assertNull(second.channelId)
        assertArrayEquals(bytes, file.readBytes())
        file.setLastModified(file.lastModified() + 1000)
        repo.refresh()
        assertEquals("News", db.library().all().single().title)
    }

    @Test
    fun trashPersistsAcrossReconciliationAndUndoLeavesBytesIntact() = runBlocking {
        val file = wav()
        repo.refresh()
        val row = db.library().all().single()
        repo.trash(row.id)
        repo.refresh()
        assertNotNull(db.library().get(row.id)!!.deletedAt)
        assertTrue(file.exists())
        repo.restore(row.id)
        assertNull(db.library().get(row.id)!!.deletedAt)
        assertTrue(file.exists())
    }

    @Test
    fun permanentDeletionRequiresTrashAndRemovesOnlySelectedAsset() = runBlocking {
        val first = wav()
        val second = wav("Imported-extra.wav")
        repo.refresh()
        val row = db.library().all().single { it.path.endsWith(first.name) }
        assertTrue(runCatching { repo.purge(listOf(row.id)) }.isFailure)
        assertTrue(first.exists())
        repo.trash(row.id)
        repo.purge(listOf(row.id))
        repo.refresh()
        assertFalse(first.exists())
        assertTrue(second.exists())
        assertEquals(1, db.library().all().size)
    }

    @Test
    fun protectedPlaybackCannotBeTrashedOrPurged() = runBlocking {
        val file = wav()
        repo.refresh()
        val row = db.library().all().single()
        protect = true
        assertTrue(runCatching { repo.trash(row.id) }.isFailure)
        assertNull(db.library().get(row.id)!!.deletedAt)
        protect = false
        repo.trash(row.id)
        protect = true
        assertTrue(runCatching { repo.purge(listOf(row.id)) }.isFailure)
        assertTrue(file.exists())
    }

    @Test
    fun exportIsByteExactAndMissingInvalidPartialFilesRemainHonest() = runBlocking {
        val file = wav()
        val broken = File(root, "iq/broken.asdriq").apply { writeBytes(byteArrayOf(1, 2)) }
        File(root, "audio/unfinished.wav.partial").writeBytes(byteArrayOf(1))
        repo.refresh()
        assertEquals(2, db.library().all().size)
        val good = db.library().all().single { it.type == "AUDIO" }
        val output = ByteArrayOutputStream()
        repo.export(good.id, output)
        assertArrayEquals(file.readBytes(), output.toByteArray())
        assertTrue(db.library().all().single { it.type == "IQ" }.error.isNotBlank())
        file.delete()
        repo.refresh()
        assertEquals("File is missing", db.library().get(good.id)!!.error)
        assertTrue(broken.exists())
        assertTrue(runCatching { repo.playable(good.id) }.isFailure)
    }

    @Test
    fun multipleIqFilesAndLegacyReferenceCoexist() = runBlocking {
        val metadata = IqMetadata(RadioConfig(437625000), 12345, 100, false)
        for (name in listOf("reference.asdriq", "iq/one.asdriq", "iq/two.asdriq")) DataOutputStream(
                File(root, name).outputStream()
            )
            .use {
                ReferenceIq.writeHeader(it, metadata)
                it.write(ByteArray(200))
            }
        repo.refresh()
        assertEquals(3, db.library().all().size)
        assertTrue(db.library().all().all { it.freqHz == 437625000L })
        val first = db.library().all().first()
        assertTrue(repo.playable(first.id).exists())
        repo.refresh()
        assertEquals(3, db.library().all().size)
    }

    @Test
    fun indexedSigMfCanOpenForPlaybackAndIsRevalidatedBeforePlaying() = runBlocking {
        val file = File(root, "iq/capture.sigmf")
        val iq = byteArrayOf(1, -2, 3, -4)
        file.outputStream().use { output ->
            SigMfArchive.write(output, 1, SampleFormat.CS16_LE, 2_000_000, "Test RSP", "Zare") { writer ->
                writer.write(BorrowedIqBlock(iq, iq.size, SampleFormat.CS16_LE, 0), 438_475_000)
            }
        }
        repo.refresh()
        val row = db.library().all().single()
        assertEquals("IQ", row.type)
        assertEquals("", row.error)
        val source = openRecordedIq(repo.playable(row.id))
        assertEquals(SampleFormat.CS16_LE, source.capabilities.sampleFormat)
        assertEquals(RadioConfig(438_475_000, 2_000_000), source.replayConfig)
        source.close()

        // The Library row is still clean. Play must catch damage that occurred after indexing.
        RandomAccessFile(file, "rw").use { it.writeByte('X'.code) }
        assertTrue(runCatching { repo.playable(row.id) }.isFailure)
    }

    @Test
    fun batchTrashValidatesProtectionBeforeChangingAnyRows() = runBlocking {
        wav()
        wav("Imported-other.wav")
        repo.refresh()
        protect = true
        val ids = db.library().all().map { it.id }
        assertTrue(runCatching { repo.trash(ids) }.isFailure)
        assertTrue(db.library().all().all { it.deletedAt == null })
        protect = false
        repo.trash(ids)
        repo.restore(ids)
        assertTrue(db.library().all().all { it.deletedAt == null })
    }

    @Test
    fun upgradeReindexesOldIqModeHintsWithoutLosingUserEdits() = runBlocking {
        val file = File(root, "iq/old.asdriq")
        val info = IqMetadata(RadioConfig(437625000), 12345, 100, false)
        DataOutputStream(file.outputStream()).use {
            ReferenceIq.writeHeader(it, info)
            it.write(ByteArray(200))
        }
        db.library()
            .insert(
                RecordingEntity(
                    "old",
                    "IQ",
                    "iq/old.asdriq",
                    12345,
                    100.0 / 1024000,
                    437625000,
                    1024000,
                    "NFM",
                    null,
                    null,
                    file.length(),
                    "keep notes",
                    title = "keep title",
                    modifiedAt = file.lastModified(),
                )
            )
        repo.refresh()
        val row = db.library().get("old")!!
        assertEquals("", row.mode)
        assertEquals("keep title", row.title)
        assertEquals("keep notes", row.notes)
        assertEquals("1", db.catalog().meta("iqHeaderIndexV2"))
        assertEquals(info, ReferenceIq.inspect(file))
    }
}
