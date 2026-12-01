package dev.carpathian.sdr

import androidx.room.Room
import dev.carpathian.sdr.channels.ChannelDatabase
import dev.carpathian.sdr.core.satellite.*
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class CompleteBackupTest {
    private val app
        get() = RuntimeEnvironment.getApplication()

    private lateinit var db: ChannelDatabase
    private lateinit var repository: SatelliteRepository
    private val preferences =
        mapOf(
            "favorite-scan" to
                mapOf(
                    "includeOther" to true,
                    "frequencyOrder" to true,
                    "observeMs" to 1250L,
                    "resumeMs" to 4500L,
                    "threshold" to -66,
                ),
            "rspRfV1" to mapOf("rsp.lna" to 7, "rsp.ifgr" to 42, "rsp.autoif" to 1),
            "rsp1bRfV1" to mapOf("rsp.lna" to 3, "rsp.ifgr" to 50, "rsp.autoif" to 0),
            "receiver-start" to mapOf("rate:RSP1A" to 2000000, "rate:RTL" to 1024000),
            "signal-id" to mapOf("manualWidth" to 26998, "snap" to false, "zoom" to 4.25f),
            "sstv-recording" to mapOf("auto" to true),
            "spectrogram-recording" to mapOf("auto" to true),
            "dmr-auto-iq" to mapOf("mode" to 2),
            "satellite-view" to mapOf("compass" to true),
        )
    private val satellite =
        SatelliteData(
            observer = Observer(41.15, -8.61, 50.0),
            minimumElevation = 25.0,
            predictionHours = 48,
            autoUpdate = true,
            entries =
                listOf(
                    SatelliteEntry(
                        25544,
                        "ISS",
                        true,
                        orbit =
                            OrbitElements(
                                25544,
                                "ISS",
                                "2026-11-14T00:00:00Z",
                                15.5,
                                0.0001,
                                51.64,
                                15.0,
                                20.0,
                                30.0,
                                0.00003,
                                "Test fixture",
                                "2026-11-14T01:00:00Z",
                            ),
                        profiles = SatelliteExamples.issProfiles(),
                        notificationMinutes = listOf(30, 120),
                    )
                ),
            selectedCatalogNumber = 25544,
            selectedProfileId = SatelliteExamples.issProfiles().first().id,
            passReminders =
                listOf(PassReminderOverride(25544, "2026-12-01T12:00:00Z", listOf(30, 120))),
            receiveCatalogVersion = 1,
        )

    private fun document() =
        ConfigurationBackup(
            emptyList(),
            emptyList(),
            emptyList(),
            mapOf(
                GraphColorPreferences.TRACE_KEY to "orange",
                GraphColorPreferences.WATERFALL_KEY to "cool-blue",
                "blackThemeV1" to true,
                "lastDestinationV1" to "Satellites",
            ),
            true,
            preferences,
            SatelliteBackup.encode(satellite),
        )

    @Before
    fun setup() {
        repository = SatelliteRepository(app)
        db =
            Room.inMemoryDatabaseBuilder(app, ChannelDatabase::class.java)
                .allowMainThreadQueries()
                .build()
        app.getSharedPreferences("radio", 0).edit().clear().commit()
    }

    @After
    fun close() {
        db.close()
    }

    @Test
    fun allSectionsSurviveExportRestoreAndFreshReaders() = runBlocking {
        val store = BackupStore(app, db, repository)
        store.restore(BackupFormat.encode(document()))
        val saved = store.export()
        store.restore(
            BackupFormat.encode(
                document()
                    .copy(
                        preferences = preferences.mapValues { emptyMap() },
                        satellites = SatelliteBackup.encode(SatelliteData()),
                    )
            )
        )
        store.restore(saved)
        assertEquals(preferences, BackupPreferences.snapshot(app))
        val freshRepository = SatelliteRepository(app)
        freshRepository.load()
        assertEquals(
            satellite.copy(status = "Satellite settings restored"),
            freshRepository.state.value,
        )
        val exported = BackupFormat.decode(store.export())
        assertEquals(document().radio + (DisplayPreferences.SNAP_TO_SIGNAL_KEY to true), exported.radio)
        assertEquals(preferences, exported.preferences)
        assertFalse(RadioService.radio.state.value.running)
        assertEquals(
            satellite.copy(status = "Satellite settings restored"),
            SatelliteBackup.decode(exported.satellites!!),
        )
    }

    @Test
    fun restoringNewBackupWithDefaultsClearsOldChoices() = runBlocking {
        val store = BackupStore(app, db, repository)
        store.restore(BackupFormat.encode(document()))
        val defaults =
            document()
                .copy(
                    radio = emptyMap(),
                    preferences = preferences.mapValues { emptyMap() },
                    satellites = SatelliteBackup.encode(SatelliteData()),
                )
        store.restore(BackupFormat.encode(defaults))
        assertFalse(app.getSharedPreferences("radio", 0).contains("lastDestinationV1"))
        assertFalse(app.getSharedPreferences("radio", 0).contains(GraphColorPreferences.TRACE_KEY))
        assertEquals(defaults.preferences, BackupPreferences.snapshot(app))
        assertTrue(repository.state.value.entries.isEmpty())
    }

    @Test
    fun restoringBackupWithoutSpectrogramPreferencePreservesCurrentChoice() = runBlocking {
        val store = BackupStore(app, db, repository)
        val wavs = RadioService.radio.textMonitor.wavs
        wavs.configure(app)
        wavs.setEnabled(true)
        val old = document().copy(preferences = preferences - "spectrogram-recording")
        store.restore(BackupFormat.encode(old))
        assertTrue(wavs.enabled.value)
        val disabled = preferences + ("spectrogram-recording" to mapOf("auto" to false))
        store.restore(BackupFormat.encode(document().copy(preferences = disabled)))
        assertFalse(wavs.enabled.value)
        assertEquals(disabled, BackupFormat.decode(store.export()).preferences)
    }

    @Test
    fun catalogAndHistoryLimitSurviveSelectiveRestoreAndOlderFiles() = runBlocking {
        val catalogs = SignalCatalogStore(app, "test-portable.json")
        val store = BackupStore(app, db, repository, catalogs)
        val raw =
            """{"format":"zare-signal-catalog","version":1,"title":"Porto","revision":"1","entries":[{"id":"b","name":"Beacon","bandwidthHz":[5000,10000]}]}"""
        store.restore(
            BackupFormat.encode(document().copy(radio = mapOf(M17_HISTORY_LIMIT_KEY to 57)))
        )
        assertEquals(57, DstarRuntime.state.value.limit)
        val empty = store.export()
        catalogs.importFrom { raw.byteInputStream() }
        val saved = store.export()
        store.restore(empty, RestoreSelection(setOf(RestorePart.SATELLITES)))
        assertEquals("Porto", catalogs.state.value.catalog?.title)
        store.restore(JSONObject(BackupFormat.encode(document())).put("version", 2).toString())
        assertEquals("Porto", catalogs.state.value.catalog?.title)
        store.restore(empty)
        assertNull(catalogs.state.value.catalog)
        store.restore(saved, RestoreSelection(setOf(RestorePart.SETTINGS)))
        assertEquals(raw, java.util.Base64.getDecoder().decode(catalogs.backup()).decodeToString())
    }

    @Test
    fun versionOneBackupPreservesNewerSections() = runBlocking {
        val store = BackupStore(app, db, repository)
        store.restore(BackupFormat.encode(document()))
        val old =
            JSONObject(
                    BackupFormat.encode(
                        document().copy(radio = emptyMap(), preferences = null, satellites = null)
                    )
                )
                .put("version", 1)
                .toString()
        store.restore(old)
        assertEquals(
            "Satellites",
            app.getSharedPreferences("radio", 0).getString("lastDestinationV1", null),
        )
        assertEquals(preferences, BackupPreferences.snapshot(app))
        assertEquals(
            satellite.copy(status = "Satellite settings restored"),
            SatelliteBackup.decode(BackupFormat.decode(store.export()).satellites!!),
        )
    }

    @Test
    fun selectiveRestoreSeparatesSatelliteAndGeneralSettings() = runBlocking {
        val store = BackupStore(app, db, repository)
        store.restore(BackupFormat.encode(document()))
        val incoming =
            document()
                .copy(
                    preferences = preferences.mapValues { emptyMap() },
                    satellites = SatelliteBackup.encode(SatelliteData()),
                )
        store.restore(BackupFormat.encode(incoming), RestoreSelection(setOf(RestorePart.SETTINGS)))
        assertEquals(incoming.preferences, BackupPreferences.snapshot(app))
        assertEquals(satellite.entries, repository.state.value.entries)
        store.restore(
            BackupFormat.encode(incoming),
            RestoreSelection(setOf(RestorePart.SATELLITES)),
        )
        assertTrue(repository.state.value.entries.isEmpty())
    }

    @Test
    fun recoveryDoesNotReplayUnselectedSectionsOverNewChanges() = runBlocking {
        val store = BackupStore(app, db, repository)
        val raw = BackupFormat.encode(document())
        store.restore(raw)
        store.stageRestore(raw, RestoreSelection(setOf(RestorePart.SETTINGS)))
        repository.favorite(25544) // An update after staging must survive unrelated recovery.
        store.recover()
        assertFalse(repository.state.value.entries.single().favorite)
        store.stageRestore(raw, RestoreSelection(setOf(RestorePart.SATELLITES)))
        app.getSharedPreferences("favorite-scan", 0).edit().putInt("threshold", -55).commit()
        store.recover()
        assertEquals(-55, app.getSharedPreferences("favorite-scan", 0).getInt("threshold", 0))
    }

    @Test
    fun stagedRestoreRecoversAllSectionsExactlyOnceAndKeepsDeviceState() = runBlocking {
        app.getSharedPreferences("satellite-alarms-v1", 0)
            .edit()
            .putString("generation", "local-generation")
            .commit()
        app.getSharedPreferences("satellites-v1-downloads", 0)
            .edit()
            .putLong("next:25544", 123456)
            .commit()
        BackupStore(app, db, repository).stageRestore(BackupFormat.encode(document()))
        assertTrue(BackupStore(app, db, repository).recover())
        assertFalse(BackupStore(app, db, repository).recover())
        assertEquals(preferences, BackupPreferences.snapshot(app))
        assertEquals(
            123456L,
            app.getSharedPreferences("satellites-v1-downloads", 0).getLong("next:25544", 0),
        )
        assertEquals(
            "local-generation",
            app.getSharedPreferences("satellite-alarms-v1", 0).getString("generation", null),
        )
    }

    @Test
    fun invalidNewSectionsAreRejectedBeforeCatalogMutation() = runBlocking {
        val store = BackupStore(app, db, repository)
        store.restore(BackupFormat.encode(document()))
        val prior = store.export()
        val bad =
            listOf(
                document().copy(preferences = mapOf("rspRfV1" to mapOf("rsp.ifgr" to 60))),
                document().copy(preferences = mapOf("rsp1bRfV1" to mapOf("rsp.autoif" to 2))),
                document().copy(preferences = mapOf("favorite-scan" to mapOf("observeMs" to 0))),
                document().copy(preferences = mapOf("permissions" to mapOf("granted" to true))),
                document().copy(preferences = mapOf("spectrogram-recording" to mapOf("auto" to 1))),
                document()
                    .copy(
                        satellites =
                            JSONObject(SatelliteBackup.encode(satellite))
                                .put("minimumElevation", 100)
                                .toString()
                    ),
                document()
                    .copy(
                        satellites =
                            JSONObject(SatelliteBackup.encode(satellite))
                                .put("predictionHours", 2.5)
                                .toString()
                    ),
                document()
                    .copy(
                        satellites =
                            JSONObject(SatelliteBackup.encode(satellite))
                                .put("autoUpdate", "true")
                                .toString()
                    ),
            )
        bad.forEach { value ->
            assertTrue(runCatching { store.restore(BackupFormat.encode(value)) }.isFailure)
        }
        assertEquals(prior, store.export())
    }
}
