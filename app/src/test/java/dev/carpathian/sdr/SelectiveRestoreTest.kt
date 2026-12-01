package dev.carpathian.sdr

import androidx.room.Room
import dev.carpathian.sdr.channels.*
import dev.carpathian.sdr.core.*
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class SelectiveRestoreTest {
    private val app
        get() = RuntimeEnvironment.getApplication()

    private lateinit var db: ChannelDatabase
    private val a =
        ChannelEntity.of(
            Channel(
                "a",
                "Current A",
                145500000,
                DemodMode.NFM,
                12500,
                notes = "current",
                favorite = true,
                zoom = 3f,
            )
        )
    private val current =
        ConfigurationBackup(
            listOf(a, a.copy(id = "b", name = "Current B")),
            listOf(ZoneEntity("old", "Current zone", "current zone", 2)),
            listOf(ZoneChannelEntity("old", "a", 4), ZoneChannelEntity("old", "b", 7)),
            mapOf(
                "fullscreen" to true,
                "floor" to -110f,
                "lastChannelV1" to "b",
                "lastZoneV1" to "old",
                "editableBandsV1" to EditableBands.encode(KnownBands.defaults),
                "bandMemoriesV1" to "{}",
                "globalChannelOrderV1" to "[\"b\",\"a\"]",
                "channelStepV1:b" to 10000L,
            ),
            true,
        )
    private val backup =
        ConfigurationBackup(
            listOf(
                a.copy(name = "Saved A", notes = "saved", favorite = false, zoom = 8f),
                a.copy(id = "c", name = "Saved C"),
            ),
            listOf(ZoneEntity("new", "Saved zone", "saved zone", 5)),
            listOf(ZoneChannelEntity("new", "a", 1), ZoneChannelEntity("new", "c", 8)),
            mapOf(
                "fullscreen" to false,
                "floor" to -90f,
                "lastChannelV1" to "c",
                "lastZoneV1" to "new",
                "editableBandsV1" to EditableBands.encode(KnownBands.defaults.take(1)),
                "bandMemoriesV1" to "{}",
                "globalChannelOrderV1" to "[\"c\",\"a\"]",
                "channelStepV1:c" to 25000L,
            ),
            false,
        )

    @Before
    fun setup() = runBlocking {
        db =
            Room.inMemoryDatabaseBuilder(app, ChannelDatabase::class.java)
                .allowMainThreadQueries()
                .build()
        app.getSharedPreferences("radio", 0).edit().clear().commit()
        app.getSharedPreferences("usbBackend", 0).edit().clear().commit()
        BackupStore(app, db).restore(BackupFormat.encode(current))
    }

    @After
    fun close() {
        db.close()
    }

    private fun only(vararg parts: RestorePart) = RestoreSelection(parts.toSet())

    private suspend fun restore(vararg parts: RestorePart) {
        BackupStore(app, db).restore(BackupFormat.encode(backup), only(*parts))
    }

    private suspend fun snapshot() = BackupFormat.decode(BackupStore(app, db).export())

    @Test
    fun all63SelectionsPreserveIndependentCategoriesAndValidReferences() {
        for (mask in 1 until (1 shl RestorePart.entries.size)) {
            val parts =
                RestorePart.entries.filterIndexed { i, _ -> mask and (1 shl i) != 0 }.toSet()
            val merged = only(*parts.toTypedArray()).apply(current, backup)
            BackupFormat.decode(BackupFormat.encode(merged))
            val withChannels = RestorePart.CHANNELS in parts
            assertEquals(
                if (withChannels) setOf("a", "c") else setOf("a", "b"),
                merged.channels.map { it.id }.toSet(),
            )
            assertEquals(
                if (withChannels) "Saved A" else "Current A",
                merged.channels.single { it.id == "a" }.name,
            )
            assertEquals(
                RestorePart.FAVORITES !in parts,
                merged.channels.single { it.id == "a" }.favorite,
            )
            if (withChannels)
                assertEquals(
                    RestorePart.FAVORITES in parts,
                    merged.channels.single { it.id == "c" }.favorite,
                )
            assertEquals(
                if (RestorePart.ZONES in parts) backup.zones else current.zones,
                merged.zones,
            )
            assertTrue(
                merged.links.all { l ->
                    merged.channels.any { it.id == l.channelId } &&
                        merged.zones.any { it.id == l.zoneId }
                }
            )
            assertEquals(
                if (RestorePart.SETTINGS in parts) false else true,
                merged.radio["fullscreen"],
            )
            assertEquals(RestorePart.SETTINGS !in parts, merged.builtIn)
            assertEquals(
                (if (RestorePart.BANDS in parts) backup else current).radio["editableBandsV1"],
                merged.radio["editableBandsV1"],
            )
            val order = JSONArray(merged.radio.getValue("globalChannelOrderV1") as String)
            val expected =
                if (RestorePart.CHANNEL_ORDER in parts) listOf("c", "a") else listOf("b", "a")
            assertEquals(
                expected.filter { id -> merged.channels.any { it.id == id } },
                List(order.length()) { order.getString(it) },
            )
        }
    }

    @Test
    fun settingsOnlyLeavesCatalogFavoritesBandsAndOrderUntouched() = runBlocking {
        restore(RestorePart.SETTINGS)
        val result = snapshot()
        assertEquals(current.channels.toSet(), result.channels.toSet())
        assertEquals(current.zones, result.zones)
        assertEquals(current.links.toSet(), result.links.toSet())
        assertEquals(false, result.radio["fullscreen"])
        assertFalse(result.builtIn)
        assertEquals(current.radio["editableBandsV1"], result.radio["editableBandsV1"])
        assertEquals(current.radio["globalChannelOrderV1"], result.radio["globalChannelOrderV1"])
    }

    @Test
    fun favoritesOnlyChangesFlagsForMatchingIdsWithoutAddingChannels() = runBlocking {
        restore(RestorePart.FAVORITES)
        val result = snapshot()
        assertEquals(
            current.channels.map { if (it.id == "a") it.copy(favorite = false) else it }.toSet(),
            result.channels.toSet(),
        )
        assertEquals(current.radio + (DisplayPreferences.SNAP_TO_SIGNAL_KEY to true), result.radio)
        assertEquals(current.zones, result.zones)
        assertTrue(result.builtIn)
    }

    @Test
    fun channelsOnlyKeepsZonesAndFavoritesButDropsOrphanLinks() = runBlocking {
        for (id in listOf("a", "b")) db.library()
            .insert(
                RecordingEntity(
                    "rec$id",
                    "WAV",
                    "/$id.wav",
                    0,
                    1.0,
                    145500000,
                    64000,
                    "NFM",
                    null,
                    id,
                    128000,
                    "",
                )
            )
        restore(RestorePart.CHANNELS)
        val result = snapshot()
        assertEquals(current.zones, result.zones)
        assertEquals(listOf(ZoneChannelEntity("old", "a", 4)), result.links)
        assertTrue(result.channels.single { it.id == "a" }.favorite)
        assertFalse(result.channels.single { it.id == "c" }.favorite)
        assertEquals("a", db.library().get("reca")!!.channelId)
        assertNull(db.library().get("recb")!!.channelId)
        assertEquals(2, db.library().all().size)
        assertNull(result.radio["lastChannelV1"])
        assertNull(result.radio["channelStepV1:b"])
    }

    @Test
    fun zonesOnlyReplacesZoneDefinitionsWithoutCreatingMissingChannels() = runBlocking {
        restore(RestorePart.ZONES)
        val result = snapshot()
        assertEquals(current.channels.toSet(), result.channels.toSet())
        assertEquals(backup.zones, result.zones)
        assertEquals(listOf(ZoneChannelEntity("new", "a", 1)), result.links)
        assertNull(result.radio["lastZoneV1"])
    }

    @Test
    fun interruptedSelectiveRestoreRecoversResolvedStateWithoutUiChoices() = runBlocking {
        val store = BackupStore(app, db)
        store.stageRestore(
            BackupFormat.encode(backup),
            only(RestorePart.BANDS, RestorePart.CHANNEL_ORDER),
        )
        assertTrue(store.recover())
        val result = snapshot()
        assertEquals(current.channels.toSet(), result.channels.toSet())
        assertEquals(current.zones, result.zones)
        assertTrue(result.builtIn)
        assertEquals(true, result.radio["fullscreen"])
        assertEquals(backup.radio["editableBandsV1"], result.radio["editableBandsV1"])
        assertEquals("[\"a\"]", result.radio["globalChannelOrderV1"])
        assertNull(result.radio["channelStepV1:c"])
        assertFalse(store.recover())
    }

    @Test
    fun fullRestoreCanReplaceBrokenCurrentSettingsWithoutExportingThem() = runBlocking {
        app.getSharedPreferences("radio", 0)
            .edit()
            .putString("fullscreen", "broken type")
            .putBoolean(DisplayPreferences.SNAP_TO_SIGNAL_KEY, false)
            .commit()
        BackupStore(app, db).restore(BackupFormat.encode(backup))
        val result = snapshot()
        assertEquals(
            backup.copy(
                radio = backup.radio + (DisplayPreferences.SNAP_TO_SIGNAL_KEY to true),
                preferences = result.preferences,
                satellites = result.satellites,
                signalCatalog = "",
            ),
            result,
        )
        assertFalse(app.getSharedPreferences("radio", 0).getBoolean("fullscreen", true))
        assertTrue(DisplayPreferences.snapToSignal(app.getSharedPreferences("radio", 0)))
    }

    @Test
    fun emptySelectionFailsBeforeChangingAnything() = runBlocking {
        val prefs = app.getSharedPreferences("radio", 0).all
        try {
            restore()
            fail()
        } catch (_: IllegalArgumentException) {}
        assertEquals(prefs, app.getSharedPreferences("radio", 0).all)
        assertEquals(current.channels.toSet(), db.catalog().channels().toSet())
        assertNull(db.catalog().meta("pendingConfigurationRestore"))
    }
}
