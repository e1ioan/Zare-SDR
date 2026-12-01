package dev.carpathian.sdr

import androidx.room.Room
import dev.carpathian.sdr.channels.*
import dev.carpathian.sdr.core.*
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
class BackupStoreTest {
    @Test
    fun snapToSignalBackupRestoreAndLegacyDefault() = runBlocking {
        val prefs = app.getSharedPreferences("radio", 0)
        val key = DisplayPreferences.SNAP_TO_SIGNAL_KEY
        val store = BackupStore(app, db)
        prefs.edit().remove(key).commit()
        val enabled = store.export()
        assertEquals(true, BackupFormat.decode(enabled).radio[key])
        prefs.edit().putBoolean(key, false).commit()
        val disabled = store.export()
        assertEquals(false, BackupFormat.decode(disabled).radio[key])
        store.restore(enabled, RestoreSelection(setOf(RestorePart.SETTINGS)))
        assertTrue(DisplayPreferences.snapToSignal(prefs))
        store.restore(disabled, RestoreSelection(setOf(RestorePart.BANDS)))
        assertTrue(DisplayPreferences.snapToSignal(prefs))
        store.restore(disabled, RestoreSelection(setOf(RestorePart.SETTINGS)))
        assertFalse(DisplayPreferences.snapToSignal(prefs))
        val old = BackupFormat.decode(enabled).let { it.copy(radio = it.radio - key) }
        store.restore(BackupFormat.encode(old), RestoreSelection(setOf(RestorePart.SETTINGS)))
        assertTrue(DisplayPreferences.snapToSignal(prefs))
    }

    @Test
    fun focusContextBackupRestoreAndLegacyDefault() = runBlocking {
        val prefs = app.getSharedPreferences("radio", 0)
        val key = DisplayPreferences.FOCUS_CONTEXT_KEY
        val store = BackupStore(app, db)
        prefs.edit().clear().commit()
        DisplayPreferences.initializeFocusContext(prefs)
        val enabled = store.export()
        assertEquals(true, BackupFormat.decode(enabled).radio[key])
        prefs.edit().putBoolean(key, false).commit()
        val disabled = store.export()
        store.restore(enabled, RestoreSelection(setOf(RestorePart.SETTINGS)))
        assertTrue(DisplayPreferences.focusContext(prefs))
        store.restore(disabled, RestoreSelection(setOf(RestorePart.BANDS)))
        assertTrue(DisplayPreferences.focusContext(prefs))
        store.restore(disabled, RestoreSelection(setOf(RestorePart.SETTINGS)))
        assertFalse(DisplayPreferences.focusContext(prefs))
        store.restore(enabled)
        val old = BackupFormat.decode(enabled).let { it.copy(radio = it.radio - key) }
        store.restore(BackupFormat.encode(old), RestoreSelection(setOf(RestorePart.SETTINGS)))
        assertFalse(DisplayPreferences.focusContext(prefs))
        assertFalse(prefs.contains(key))
        DisplayPreferences.initializeFocusContext(prefs)
        assertFalse(DisplayPreferences.focusContext(prefs))
    }

    @Test
    fun liveAudioMixIsOptInAndRoundTripsOnlyWithSettings() = runBlocking {
        val prefs = app.getSharedPreferences("radio", 0)
        val store = BackupStore(app, db)
        prefs.edit().remove(MIX_LIVE_RADIO).commit()
        val legacy = store.export()
        assertFalse(prefs.getBoolean(MIX_LIVE_RADIO, false))
        prefs.edit().putBoolean(MIX_LIVE_RADIO, true).commit()
        val enabled = store.export()
        assertEquals(true, BackupFormat.decode(enabled).radio[MIX_LIVE_RADIO])
        prefs.edit().putBoolean(MIX_LIVE_RADIO, false).commit()
        store.restore(enabled, RestoreSelection(setOf(RestorePart.BANDS)))
        assertFalse(prefs.getBoolean(MIX_LIVE_RADIO, false))
        store.restore(enabled, RestoreSelection(setOf(RestorePart.SETTINGS)))
        assertTrue(prefs.getBoolean(MIX_LIVE_RADIO, false))
        store.restore(legacy, RestoreSelection(setOf(RestorePart.SETTINGS)))
        assertFalse(prefs.getBoolean(MIX_LIVE_RADIO, false))
    }

    private val app
        get() = RuntimeEnvironment.getApplication()

    @Test
    fun zoneSpectrumVisibilitySurvivesBackupAndFiltersMissingZones() = runBlocking {
        val key = ZoneSpectrumVisibility.KEY
        val prefs = app.getSharedPreferences("radio", 0)
        val store = BackupStore(app, db)
        store.restore(BackupFormat.encode(value()))
        val old = store.export()
        prefs.edit().putString(key, "[\"z\",\"deleted\"]").commit()
        val saved = store.export()
        assertEquals(
            setOf("z"),
            ZoneSpectrumVisibility.decode(BackupFormat.decode(saved).radio[key] as String),
        )
        store.restore(old, RestoreSelection(setOf(RestorePart.SETTINGS)))
        assertTrue(ZoneSpectrumVisibility(prefs).hidden.isEmpty())
        store.restore(saved, RestoreSelection(setOf(RestorePart.SETTINGS)))
        assertEquals(setOf("z"), ZoneSpectrumVisibility(prefs).hidden)
        val noZones = BackupFormat.decode(old).copy(zones = emptyList(), links = emptyList())
        store.restore(BackupFormat.encode(noZones), RestoreSelection(setOf(RestorePart.ZONES)))
        assertTrue(ZoneSpectrumVisibility(prefs).hidden.isEmpty())
    }

    private lateinit var db: ChannelDatabase
    private val channel =
        ChannelEntity.of(
            Channel(
                "a",
                "Porto",
                145500000,
                DemodMode.NFM,
                12500,
                "notes",
                true,
                -65,
                14,
                1024000,
                true,
                null,
                4f,
                decoder = "DMR",
                dmrKeyRef = "vault-ref",
            )
        )

    @Test
    fun m17NormalExportsAndDiagnosticsExcludeAnInstalledKey() = runBlocking {
        val secret =
            byteArrayOf(
                0x27,
                0x1a,
                0x70,
                0x65,
                0x35,
                0x22,
                0x13,
                0x7e,
                0x60,
                0x22,
                0x37,
                0x55,
                0x4a,
                0x60,
                0x16,
                0x04,
            )
        val hex = secret.joinToString("") { "%02x".format(it) }
        val file = java.io.File(app.noBackupFilesDir, "dmr-keys.json")
        val profile = dev.carpathian.sdr.core.decoders.M17KeyProfile.AES_128
        val vault = DmrKeyStore(file) { javax.crypto.spec.SecretKeySpec(ByteArray(16), "AES") }
        val ref = vault.save(null, "M17 test", 0, secret, profile.vaultId).id
        val row = channel.copy(decoder = "M17", dmrKeyRef = ref)
        val fixture = ConfigurationBackup(listOf(row), emptyList(), emptyList(), emptyMap(), true)
        val backup = BackupStore(app, db)
        try {
            backup.restore(BackupFormat.encode(fixture))
            M17Runtime.selectKey(ref, profile, secret, row.freqHz, M17Runtime.vaultRevision)
            val json = backup.export()
            assertEquals(ref, BackupFormat.decode(json).channels.single().dmrKeyRef)
            val channels = listOf(row.model())
            val csv = ChannelCsv.encode(channels, ChannelCatalog(channels))
            for (bytes in
                listOf(
                    json.toByteArray(),
                    csv,
                    RadioController().exportLog().toByteArray(),
                    file.readBytes(),
                )) {
                assertFalse(bytes.decodeToString().contains(hex, ignoreCase = true))
                assertFalse(bytes.toList().windowed(secret.size).any { it == secret.toList() })
            }
        } finally {
            M17Runtime.setEnabled(false)
            file.delete()
            secret.fill(0)
        }
    }

    @Test
    fun aprsFrequencyRoundTripsAndRejectsInvalidBackupValues() {
        fun backup(hz: Long) =
            ConfigurationBackup(
                emptyList(),
                emptyList(),
                emptyList(),
                mapOf("aprsFrequencyHzV1" to hz),
                true,
            )
        val restored = BackupFormat.decode(BackupFormat.encode(backup(144_390_000)))
        assertEquals(144_390_000L, restored.radio["aprsFrequencyHzV1"])
        assertTrue(runCatching { BackupFormat.encode(backup(0)) }.isFailure)
    }

    @Test
    fun rspChannelRecallBackupAndRestartPreserveNativeRate() = runBlocking {
        for (rate in listOf(2_000_000, 5_120_000)) {
            val config = RadioConfig(130_875_000, rate)
            val preset =
                StationPreset("rsp", "Airband", config, ReceiverSettings(mode = DemodMode.AM))
            val snapshot = StationPresets.encode(listOf(preset))
            val savedChannel =
                ChannelEntity.of(
                    Channel(
                        "rsp",
                        "Airband",
                        config.frequencyHz,
                        DemodMode.AM,
                        10000,
                        sampleRate = rate,
                        legacySnapshot = snapshot,
                    )
                )
            val backup =
                ConfigurationBackup(
                    listOf(savedChannel),
                    emptyList(),
                    emptyList(),
                    mapOf(
                        "lastReceiverV1" to snapshot,
                        "rate" to rate,
                        "frequency" to "130.875000",
                    ),
                    true,
                )
            val store = BackupStore(app, db)
            store.restore(BackupFormat.encode(backup))
            val exported = store.export()
            store.restore(exported)
            val imported = BackupFormat.decode(store.export())
            assertEquals(rate, imported.channels.single().sampleRate)
            val restarted = LastRadioSession(app.getSharedPreferences("radio", 0)).read()
            assertEquals(rate, restarted.preset.radio.sampleRate)
            val radio = RadioController()
            radio.restoreOnce(restarted.preset)
            assertFalse(radio.state.value.running)
            assertEquals(config, radio.state.value.config)
            val recalled = imported.channels.single().model().resolve(restarted.preset)
            RspSource.CAPABILITIES.validate(recalled.radio)
            assertEquals(config, recalled.radio)
        }
    }

    @Test
    fun oldBackupWithoutDecoderRestoresNone() {
        val envelope = JSONObject(BackupFormat.encode(value()))
        val payload = JSONObject(envelope.getString("payload"))
        payload.getJSONArray("channels").getJSONObject(0).remove("decoder")
        val raw = payload.toString()
        val hash =
            java.security.MessageDigest.getInstance("SHA-256")
                .digest(raw.toByteArray())
                .joinToString("") { "%02x".format(it) }
        envelope.put("payload", raw).put("sha256", hash)
        assertNull(BackupFormat.decode(envelope.toString()).channels.single().decoder)
    }

    @Before
    fun setup() {
        db =
            Room.inMemoryDatabaseBuilder(app, ChannelDatabase::class.java)
                .allowMainThreadQueries()
                .build()
        app.getSharedPreferences("radio", 0).edit().clear().commit()
        app.getSharedPreferences("usbBackend", 0).edit().clear().commit()
    }

    @After
    fun close() {
        db.close()
    }

    private fun value() =
        ConfigurationBackup(
            listOf(channel),
            listOf(ZoneEntity("z", "Local", "local", 3)),
            listOf(ZoneChannelEntity("z", "a", 7)),
            mapOf(
                "fullscreen" to false,
                "dmrShowUnverifiedFramesV1" to true,
                MAP_MODE_KEY to 1,
                "displayRange" to 52f,
                "channelStepV1:a" to 12500L,
                "globalChannelOrderV1" to "[\"a\"]",
                "editableBandsV1" to EditableBands.encode(KnownBands.defaults),
            ),
            false,
        )

    private suspend fun recording(id: String, channelId: String) {
        db.library()
            .insert(
                RecordingEntity(
                    id,
                    "WAV",
                    "/private/$id.wav",
                    1L,
                    2.0,
                    145500000,
                    64000,
                    "NFM",
                    null,
                    channelId,
                    256000,
                    "kept",
                )
            )
    }

    @Test
    fun fullRoundTripPreservesAdvancedFieldsAndTypes() = runBlocking {
        val original = value()
        BackupStore(app, db).restore(BackupFormat.encode(original))
        val exported = BackupFormat.decode(BackupStore(app, db).export())
        assertEquals(
            original.copy(
                radio = original.radio + (DisplayPreferences.SNAP_TO_SIGNAL_KEY to true),
                preferences = exported.preferences,
                satellites = exported.satellites,
                signalCatalog = "",
            ),
            exported,
        )
        assertEquals(12500L, app.getSharedPreferences("radio", 0).getLong("channelStepV1:a", 0))
        assertTrue(
            app.getSharedPreferences("radio", 0).getBoolean("dmrShowUnverifiedFramesV1", false)
        )
        assertEquals("1", db.catalog().meta("legacyImported"))
        assertFalse(BackupStore(app, db).recover())
    }

    @Test
    fun replacementPreservesFilesAndMatchingLinksButUnlinksRemovedChannels() = runBlocking {
        db.catalog().channel(channel)
        db.catalog().channel(channel.copy(id = "removed", name = "Other"))
        recording("keep", "a")
        recording("orphan", "removed")
        BackupStore(app, db)
            .restore(
                BackupFormat.encode(
                    value().copy(channels = listOf(channel.copy(name = "Restored")))
                )
            )
        assertEquals("a", db.library().get("keep")!!.channelId)
        assertNull(db.library().get("orphan")!!.channelId)
        assertEquals("/private/orphan.wav", db.library().get("orphan")!!.path)
        assertEquals(2, db.library().all().size)
        assertEquals("Restored", db.catalog().channels().single().name)
    }

    @Test
    fun invalidBackupDoesNotMutateDatabaseOrPreferences() = runBlocking {
        db.catalog().channel(channel)
        val original = BackupFormat.encode(value())
        val bad = JSONObject(original).put("sha256", "wrong").toString()
        try {
            BackupStore(app, db).restore(bad)
            fail()
        } catch (_: IllegalArgumentException) {}
        assertEquals(listOf(channel), db.catalog().channels())
        assertTrue(app.getSharedPreferences("radio", 0).all.isEmpty())
        assertNull(db.catalog().meta("pendingConfigurationRestore"))
    }

    @Test
    fun rejectsFutureVersionAndDanglingDuplicateData() {
        val original = BackupFormat.encode(value())
        try {
            BackupFormat.decode(
                JSONObject(original).put("version", BackupFormat.VERSION + 1).toString()
            )
            fail()
        } catch (_: IllegalArgumentException) {}
        for (v in
            listOf(
                value().copy(channels = listOf(channel, channel)),
                value().copy(links = listOf(ZoneChannelEntity("z", "missing", 0))),
                value().copy(radio = mapOf("rate" to 0)),
                value().copy(radio = mapOf("rate" to -1)),
                value().copy(radio = mapOf(MAP_MODE_KEY to 3)),
                value().copy(radio = mapOf(MAP_MODE_KEY to -1)),
                value().copy(radio = mapOf("nativeFrontend" to true)),
            )) {
            try {
                BackupFormat.encode(v)
                fail()
            } catch (_: IllegalArgumentException) {}
        }
    }

    @Test
    fun journalRecoveryFinishesBothPreferenceStoresAndIsIdempotent() = runBlocking {
        val v = value()
        BackupStore(app, db).stageRestore(BackupFormat.encode(v))
        app.getSharedPreferences("radio", 0)
            .edit()
            .putBoolean("fullscreen", true)
            .putBoolean("notificationsAsked", true)
            .commit()
        assertTrue(BackupStore(app, db).recover())
        assertFalse(app.getSharedPreferences("radio", 0).getBoolean("fullscreen", true))
        assertTrue(app.getSharedPreferences("radio", 0).getBoolean("notificationsAsked", false))
        assertFalse(app.getSharedPreferences("usbBackend", 0).getBoolean("builtIn", true))
        assertNull(db.catalog().meta("pendingConfigurationRestore"))
        assertFalse(BackupStore(app, db).recover())
    }

    @Test
    fun largeRestoreJournalUsesBoundedRowsAndRecoversAllChannels() = runBlocking {
        val rows =
            listOf(channel) +
                List(1100) { n ->
                    channel.copy(id = "ch$n", name = "Channel $n", notes = "x".repeat(2000))
                }
        val document = BackupFormat.encode(value().copy(channels = rows))
        assertTrue(document.length > 2 * 1024 * 1024)
        val store = BackupStore(app, db)
        store.stageRestore(document)
        val count = db.catalog().meta("pendingConfigurationRestore")!!.toInt()
        assertTrue(count > 1)
        repeat(count) {
            assertTrue(db.catalog().meta("configurationRestoreChunk:$it")!!.length <= 65536)
        }
        assertTrue(store.recover())
        assertEquals(rows.size, db.catalog().channels().size)
        assertNull(db.catalog().meta("configurationRestoreChunk:0"))
    }

    @Test
    fun rejectsDeeplyNestedSettingsWithoutPublishingBands() {
        val before = KnownBands.shortcuts
        try {
            BackupFormat.encode(
                value().copy(radio = mapOf("editableBandsV1" to "[".repeat(64) + "]".repeat(64)))
            )
            fail()
        } catch (_: IllegalArgumentException) {}
        assertEquals(before, KnownBands.shortcuts)
    }

    @Test
    fun editingBandBoundsDoesNotPreventBackingUpAnOlderValidMemory() {
        val band =
            BandShortcut(
                FrequencyBand(144000000, 146000000, "Custom"),
                145500000,
                ReceiverSettings(DemodMode.NFM),
                12500,
                "custom",
            )
        val preset =
            StationPreset(
                "old",
                "Old memory",
                RadioConfig(433920000),
                ReceiverSettings(DemodMode.NFM),
            )
        val memories =
            JSONObject()
                .put(
                    "custom",
                    JSONObject()
                        .put("preset", StationPresets.encode(listOf(preset)))
                        .put("range", 45)
                        .put("auto", true)
                        .put("snap", true),
                )
                .toString()
        val settings =
            mapOf(
                "editableBandsV1" to EditableBands.encode(listOf(band)),
                "bandMemoriesV1" to memories,
                M17_HISTORY_LIMIT_KEY to 256,
            )
        val restored = BackupFormat.decode(BackupFormat.encode(value().copy(radio = settings)))
        assertEquals(settings, restored.radio)
    }

    @Test
    fun unicodeAtJournalBoundarySurvivesDatabaseRecovery() = runBlocking {
        val rows =
            listOf(channel) +
                List(90) { n ->
                    channel.copy(id = "emoji$n", name = "Unicode $n", notes = "😀".repeat(900))
                }
        var document: String? = null
        var expected = rows
        for (pad in 1..80) {
            val candidateRows =
                rows.toMutableList().also { it[0] = it[0].copy(name = "x".repeat(pad)) }
            val candidate = BackupFormat.encode(value().copy(channels = candidateRows))
            if (
                (65536 until candidate.length step 65536).any {
                    Character.isHighSurrogate(candidate[it - 1]) &&
                        Character.isLowSurrogate(candidate[it])
                }
            ) {
                document = candidate
                expected = candidateRows
                break
            }
        }
        assertNotNull("Fixture must cross a surrogate-pair boundary", document)
        val store = BackupStore(app, db)
        store.stageRestore(document!!)
        val count = db.catalog().meta("pendingConfigurationRestore")!!.toInt()
        repeat(count) {
            val chunk = db.catalog().meta("configurationRestoreChunk:$it")!!
            assertFalse(Character.isHighSurrogate(chunk.last()))
            assertFalse(Character.isLowSurrogate(chunk.first()))
        }
        assertTrue(store.recover())
        assertEquals(expected.sortedBy { it.id }, db.catalog().channels().sortedBy { it.id })
    }

    @Test
    fun boundedReaderRejectsOversizeAndBadJson() {
        try {
            BackupFormat.read(ByteArray(BackupFormat.MAX_BYTES + 1).inputStream())
            fail()
        } catch (_: IllegalArgumentException) {}
        try {
            BackupFormat.read("not JSON".byteInputStream())
            fail()
        } catch (_: Exception) {}
    }

    @Test
    fun exportingDoesNotIncludePermissionOrRemovedBackendFlags() = runBlocking {
        app.getSharedPreferences("radio", 0)
            .edit()
            .putBoolean("notificationsAsked", true)
            .putBoolean("adsbNativeFrontendV1", false)
            .putBoolean("fullscreen", false)
            .commit()
        val restored = BackupFormat.decode(BackupStore(app, db).export())
        assertEquals(
            mapOf("fullscreen" to false, DisplayPreferences.SNAP_TO_SIGNAL_KEY to true),
            restored.radio,
        )
    }

    @Test
    fun dmrSettingsRemainTypedAndSelective() = runBlocking {
        val settings =
            mapOf<String, Any>(
                "dmrSlotV1" to 2,
                "dmrColorV1" to 4,
                "dmrTargetV1" to 19535L,
                "dmrAllowInvalidNmeaChecksumV1" to true,
                "selectedDecoderV1" to "DMR",
            )
        val incoming = value().copy(radio = settings)
        assertEquals(settings, BackupFormat.decode(BackupFormat.encode(incoming)).radio)
        val prefs = app.getSharedPreferences("radio", 0)
        prefs.edit().putInt("dmrSlotV1", 1).commit()
        BackupStore(app, db)
            .restore(BackupFormat.encode(incoming), RestoreSelection(setOf(RestorePart.CHANNELS)))
        assertEquals(1, prefs.getInt("dmrSlotV1", 0))
        assertFalse(prefs.getBoolean("dmrAllowInvalidNmeaChecksumV1", false))
        BackupStore(app, db)
            .restore(BackupFormat.encode(incoming), RestoreSelection(setOf(RestorePart.SETTINGS)))
        assertEquals(2, prefs.getInt("dmrSlotV1", 0))
        assertEquals(19535L, prefs.getLong("dmrTargetV1", 0))
        assertTrue(prefs.getBoolean("dmrAllowInvalidNmeaChecksumV1", false))
        assertEquals(
            true,
            BackupFormat.decode(BackupStore(app, db).export())
                .radio["dmrAllowInvalidNmeaChecksumV1"],
        )
        val older = incoming.copy(radio = settings - "dmrAllowInvalidNmeaChecksumV1")
        BackupStore(app, db)
            .restore(BackupFormat.encode(older), RestoreSelection(setOf(RestorePart.SETTINGS)))
        assertFalse(prefs.getBoolean("dmrAllowInvalidNmeaChecksumV1", false))
        for ((key, bad) in
            mapOf(
                "dmrSlotV1" to 3,
                "dmrColorV1" to 16,
                "dmrTargetV1" to 16777216L,
                "dmrAllowInvalidNmeaChecksumV1" to "true",
            )) {
            try {
                BackupFormat.decode(
                    BackupFormat.encode(incoming.copy(radio = settings + (key to bad)))
                )
                fail("Accepted invalid $key")
            } catch (_: IllegalArgumentException) {}
        }
    }

    @Test
    fun bandBackupRestoresMyBandsRegionChoicesAndDeletedPresetsTogether() = runBlocking {
        val prefs = app.getSharedPreferences("radio", 0)
        try {
            val live = EditableBands(prefs)
            live.applyRegions(BandRegionSelection(setOf("worldwide", "brazil")))
            val deleted = live.entries.last()
            live.delete(deleted)
            val custom = live.entries.first().copy(id = "porto")
            live.save(custom)
            val expected = live.entries
            val backups = BackupStore(app, db)
            val backup = backups.export()
            prefs.edit().clear().commit()
            backups.restore(backup, RestoreSelection(setOf(RestorePart.SETTINGS)))
            assertFalse(prefs.contains(BandRegionSelection.KEY))
            backups.restore(backup, RestoreSelection(setOf(RestorePart.BANDS)))
            val restored = EditableBands(prefs)
            assertEquals(expected, restored.entries)
            assertEquals(setOf("worldwide", "brazil"), restored.regions.selected)
            assertEquals(setOf(deleted.id), restored.regions.hidden)
            assertEquals(custom, restored.entries.first())
            val legacy = value().copy(radio = mapOf("editableBandsV1" to EditableBands.encode(listOf(custom))))
            backups.restore(BackupFormat.encode(legacy), RestoreSelection(setOf(RestorePart.BANDS)))
            assertEquals(BandRegionSelection(), EditableBands(prefs).regions)
            assertEquals(listOf(custom), EditableBands(prefs).entries)
        } finally {
            KnownBands.configure(KnownBands.defaults)
            BandDisplayState.bands = KnownBands.defaults
        }
    }
}
