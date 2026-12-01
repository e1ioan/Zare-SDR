package dev.carpathian.sdr.channels

import androidx.room.Room
import dev.carpathian.sdr.core.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class ChannelRepositoryTest {
    private lateinit var db: ChannelDatabase
    private lateinit var repo: ChannelRepository
    private val a =
        Channel(
            "a",
            "Satellite",
            437625000,
            DemodMode.NFM,
            12500,
            decoder = "DMR",
            dmrKeyRef = "test-key-ref",
        )
    private val b = a.copy(id = "b", name = "Second", freqHz = 437700000)

    @Before
    fun setup() {
        db =
            Room.inMemoryDatabaseBuilder(
                    RuntimeEnvironment.getApplication(),
                    ChannelDatabase::class.java,
                )
                .allowMainThreadQueries()
                .build()
        repo = ChannelRepository(db)
    }

    @After
    fun close() {
        db.close()
    }

    private suspend fun snapshot() = repo.catalog.first { it.ready }

    @Test
    fun cloneDraftOnlyCreatesNewRowOnSaveAndKeepsMembershipsIndependent() = runBlocking {
        repo.initialize(emptyList(), null, null)
        val zone = repo.createZone("DMR")
        repo.save(a, setOf(zone))
        val before = snapshot()
        val clone = a.cloneAsNew()
        assertEquals(before, snapshot())
        repo.save(clone, before.zoneIds(a.id))
        val saved = snapshot()
        assertEquals(2, saved.channels.size)
        assertEquals(a, saved.channels.single { it.id == a.id })
        assertEquals(before.zoneIds(a.id), saved.zoneIds(clone.id))
        repo.save(clone.copy(name = "Changed", freqHz = 433450000), emptySet())
        assertEquals(a, snapshot().channels.single { it.id == a.id })
        assertEquals(setOf(zone), snapshot().zoneIds(a.id))
    }

    @Test
    fun migrationIsAtomicOnceAndPreservesFullPreset() = runBlocking {
        val old =
            StationPreset(
                "old",
                "Old",
                RadioConfig(97400000, 2048000, 3),
                ReceiverSettings(DemodMode.AM, 25000, true, -45, 16000, false, 3200),
                .7f,
                true,
                8f,
                -90f,
                false,
                100,
                true,
            )
        repo.initialize(listOf(old), StationPresets.encode(listOf(old)), null)
        repo.initialize(listOf(old.copy(id = "unwanted")), null, null)
        val c = snapshot().channels.single()
        assertEquals(old, c.resolve(old))
        assertEquals(old.id, c.id)
        assertEquals(StationPresets.encode(listOf(old)), db.catalog().meta("legacyBackup"))
    }

    @Test
    fun emptyMigrationStaysEmptyOnSecondInitialization() = runBlocking {
        repo.initialize(emptyList(), StationPresets.encode(emptyList()), null)
        repo.initialize(
            listOf(StationPreset("legacy", "Legacy", RadioConfig(), ReceiverSettings.DEFAULT)),
            null,
            null,
        )
        assertTrue(snapshot().channels.isEmpty())
    }

    @Test
    fun addMoveAndZoneDeleteNeverDuplicateOrDeleteChannels() = runBlocking {
        repo.initialize(emptyList(), null, null)
        val x = repo.createZone("Favorites 2")
        val y = repo.createZone("Satellites")
        val z = repo.createZone("Cubesats")
        repo.save(a, setOf(x, z))
        repo.assign(setOf(a.id), y)
        repo.assign(setOf(a.id), y)
        assertEquals(setOf(x, y, z), snapshot().zoneIds(a.id))
        assertEquals(1, snapshot().channels.size)
        repo.assign(setOf(a.id), y, x)
        assertEquals(setOf(y, z), snapshot().zoneIds(a.id))
        repo.deleteZone(y)
        assertEquals(listOf(a), snapshot().channels)
        assertEquals(setOf(z), snapshot().zoneIds(a.id))
    }

    @Test
    fun editingUpsertsInPlaceAndKeepsZonePosition() = runBlocking {
        repo.initialize(emptyList(), null, null)
        val zone = repo.createZone("Zone")
        repo.save(a, setOf(zone))
        repo.save(b, setOf(zone))
        repo.reorder(zone, listOf(b.id, a.id))
        repo.save(b.copy(name = "Renamed"), setOf(zone))
        assertEquals(listOf(b.id, a.id), snapshot().visible(zone).map { it.id })
        assertEquals(2, snapshot().links.size)
    }

    @Test
    fun deleteAndUndoRestoreMembershipAndOrder() = runBlocking {
        repo.initialize(emptyList(), null, null)
        val zone = repo.createZone("Zone")
        repo.save(a, setOf(zone))
        repo.save(b, setOf(zone))
        val undo = repo.deleteChannels(setOf(a.id))
        assertEquals(listOf(b), snapshot().channels)
        repo.restore(undo)
        assertEquals(listOf(a, b), snapshot().visible(zone))
        val zoneUndo = repo.deleteZone(zone)
        repo.restore(zoneUndo)
        assertEquals(listOf(a, b), snapshot().visible(zone))
    }

    @Test
    fun invalidZoneSaveRollsBackAndNamesAreUnique() = runBlocking {
        repo.initialize(emptyList(), null, null)
        repo.createZone("Satellites")
        assertTrue(runCatching { repo.createZone("SATELLITES") }.isFailure)
        assertTrue(runCatching { repo.save(a, setOf("missing")) }.isFailure)
        assertTrue(snapshot().channels.isEmpty())
    }

    @Test
    fun reorderRequiresExactMembershipAndUndoSkipsRemovedZones() = runBlocking {
        repo.initialize(emptyList(), null, null)
        val zone = repo.createZone("Zone")
        repo.save(a, setOf(zone))
        repo.save(b, setOf(zone))
        assertTrue(runCatching { repo.reorder(zone, listOf(a.id)) }.isFailure)
        assertEquals(listOf(a, b), snapshot().visible(zone))
        val undo = repo.deleteChannels(setOf(a.id))
        repo.deleteZone(zone)
        repo.restore(undo)
        assertEquals(2, snapshot().channels.size)
        assertTrue(snapshot().links.isEmpty())
    }

    @Test
    fun deletingChannelDoesNotDeleteRecordingOrDecodedFileIndex() = runBlocking {
        repo.initialize(emptyList(), null, null)
        repo.save(a, emptySet())
        db.openHelper.writableDatabase.execSQL(
            "INSERT INTO recordings (id,type,path,startedAt,durationS,freqHz,sampleRate,mode,satelliteId,channelId,sizeBytes,notes) VALUES ('r','AUDIO','audio/station.wav',0,1.0,437625000,64000,'NFM',NULL,'a',128044,'')"
        )
        db.openHelper.writableDatabase.execSQL(
            "INSERT INTO decoded VALUES ('d','r','SSTV','images/test.png',0)"
        )
        val undo = repo.deleteChannels(setOf(a.id))
        db.openHelper.readableDatabase.query("SELECT channelId FROM recordings WHERE id='r'").use {
            assertTrue(it.moveToFirst())
            assertTrue(it.isNull(0))
        }
        db.openHelper.readableDatabase.query("SELECT recordingId FROM decoded WHERE id='d'").use {
            assertTrue(it.moveToFirst())
            assertEquals("r", it.getString(0))
        }
        repo.restore(undo)
        db.openHelper.readableDatabase.query("SELECT channelId FROM recordings WHERE id='r'").use {
            assertTrue(it.moveToFirst())
            assertEquals("a", it.getString(0))
        }
    }

    private fun csv(rows: String) =
        ChannelCsv.decode(
            ("Name,Frequency_Hz,Mode,Bandwidth_Hz,Zones,Notes\n" + rows).toByteArray()
        )

    @Test
    fun csvPreviewDoesNotWriteAndImportSharesCaseInsensitiveZones() = runBlocking {
        repo.initialize(emptyList(), null, null)
        val target = repo.createZone("Local")
        repo.createZone("Satellites")
        val doc =
            csv(
                "One,437625000,NFM,12500,satellites;Cubesats,Downlink\nTwo,437700000,NFM,25000,Satellites,\n"
            )
        val before = snapshot()
        ChannelCsv.plan(doc, before, ChannelCsv.Policy.SKIP)
        assertTrue(snapshot().channels.isEmpty())
        val result = repo.importCsv(doc, ChannelCsv.Policy.SKIP, target, before)
        assertEquals(2, result.added)
        val after = snapshot()
        assertEquals(3, after.zones.size)
        val one = after.channels.single { it.name == "One" }
        assertEquals(3, after.zoneIds(one.id).size)
        assertEquals(2, after.channels.size)
        assertEquals(2, after.visible(target).size)
    }

    @Test
    fun csvUpdateRetainsIdentityAdvancedFavoritesMembershipAndOrder() = runBlocking {
        repo.initialize(emptyList(), null, null)
        val zone = repo.createZone("Original")
        val saved = a.copy(favorite = true, gainIndex = 4, squelchDbfs = -44, sampleRate = 2048000)
        repo.save(saved, setOf(zone))
        repo.save(b, setOf(zone))
        val doc = csv("Satellite,437625000,NFM,25000,New,Updated note\n")
        val result = repo.importCsv(doc, ChannelCsv.Policy.UPDATE, null, snapshot())
        assertEquals(1, result.updated)
        val after = snapshot()
        val updated = after.channels.single { it.id == a.id }
        assertTrue(updated.favorite)
        assertEquals(4, updated.gainIndex)
        assertEquals(-44, updated.squelchDbfs)
        assertEquals(2048000, updated.sampleRate)
        assertEquals("Updated note", updated.notes)
        assertEquals(25000, updated.bandwidthHz)
        assertEquals(listOf(a.id, b.id), after.visible(zone).map { it.id })
        assertEquals(2, after.zoneIds(a.id).size)
    }

    @Test
    fun csvSkipDoesNotAddTargetToSkippedChannelsAndKeepBothHasNewIdentity() = runBlocking {
        repo.initialize(emptyList(), null, null)
        repo.save(a, emptySet())
        val zone = repo.createZone("Target")
        val doc = csv("Satellite,437625000,NFM,25000,,Changed\nNew,97400000,WFM,200000,,\n")
        val result = repo.importCsv(doc, ChannelCsv.Policy.SKIP, zone, snapshot())
        assertEquals(1, result.skipped)
        assertEquals(1, result.added)
        assertTrue(snapshot().zoneIds(a.id).isEmpty())
        assertEquals(a, snapshot().channels.single { it.id == a.id })
        val both = repo.importCsv(doc, ChannelCsv.Policy.KEEP_BOTH, null, snapshot())
        assertEquals(2, both.added)
        val after = snapshot()
        assertEquals(4, after.channels.size)
        assertEquals(2, after.channels.count { it.name == a.name })
    }

    @Test
    fun csvStalePreviewAndMissingTargetCannotPartiallyImport() = runBlocking {
        repo.initialize(emptyList(), null, null)
        val doc = csv("One,437625000,NFM,12500,NewZone,\n")
        val stale = snapshot()
        repo.save(a, emptySet())
        assertTrue(
            runCatching { repo.importCsv(doc, ChannelCsv.Policy.SKIP, null, stale) }.isFailure
        )
        assertTrue(snapshot().zones.isEmpty())
        assertEquals(listOf(a), snapshot().channels)
        assertTrue(
            runCatching { repo.importCsv(doc, ChannelCsv.Policy.SKIP, "missing", snapshot()) }
                .isFailure
        )
        assertTrue(snapshot().zones.isEmpty())
    }

    @Test
    fun csvAmbiguousUpdateIsRejectedWithoutChangingAnyChannels() = runBlocking {
        repo.initialize(emptyList(), null, null)
        repo.save(a, emptySet())
        repo.save(a.copy(id = "duplicate"), emptySet())
        val doc = csv("Satellite,437625000,NFM,25000,NewZone,Changed\nNew,97400000,WFM,200000,,\n")
        val before = snapshot()
        assertTrue(
            runCatching { repo.importCsv(doc, ChannelCsv.Policy.UPDATE, null, before) }.isFailure
        )
        assertEquals(before, snapshot())
    }

    @Test
    fun channelAndDraftZonesCommitTogetherAndZoomSurvivesCsvUpdate() = runBlocking {
        repo.initialize(emptyList(), null, null)
        repo.save(a.copy(zoom = 5.5f), emptySet(), listOf("New zone", "new ZONE"))
        val saved = snapshot()
        assertEquals(1, saved.zones.size)
        assertEquals(1, saved.links.size)
        assertEquals(5.5f, saved.channels.single().zoom)
        val doc = csv("Satellite,437625000,NFM,25000,Other,Updated\n")
        repo.importCsv(doc, ChannelCsv.Policy.UPDATE, null, saved)
        assertEquals(5.5f, snapshot().channels.single().zoom)
        assertTrue(
            runCatching { repo.save(b, emptySet(), listOf("Would be new", "Invalid;zone")) }
                .isFailure
        )
        assertFalse(snapshot().zones.any { it.name == "Would be new" })
        assertEquals(1, snapshot().channels.size)
    }

    @Test
    fun zoneReorderingPersistsWithoutChangingChannelsOrMemberships() = runBlocking {
        repo.initialize(emptyList(), null, null)
        val x = repo.createZone("One")
        val y = repo.createZone("Two")
        val z = repo.createZone("Three")
        repo.save(a, setOf(x, z))
        val before = snapshot()
        repo.reorderZones(listOf(z, x, y))
        assertEquals(listOf(z, x, y), db.catalog().zones().map { it.id })
        assertEquals(before.channels, snapshot().channels)
        assertEquals(before.links, snapshot().links)
        assertTrue(runCatching { repo.reorderZones(listOf(z, z, x)) }.isFailure)
        assertEquals(listOf(z, x, y), db.catalog().zones().map { it.id })
    }
}
