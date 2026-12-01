package dev.carpathian.sdr

import android.content.Context
import androidx.room.withTransaction
import dev.carpathian.sdr.channels.*
import dev.carpathian.sdr.core.*
import dev.carpathian.sdr.core.signalid.SignalCatalogFile
import java.io.InputStream
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

/**
 * Portable configuration only. No paths, recordings, permissions, running state or raw database.
 */
internal data class ConfigurationBackup(
    val channels: List<ChannelEntity>,
    val zones: List<ZoneEntity>,
    val links: List<ZoneChannelEntity>,
    val radio: Map<String, Any>,
    val builtIn: Boolean,
    val preferences: Map<String, Map<String, Any>>? = null,
    val satellites: String? = null,
    val signalCatalog: String? =
        null, // Absent in older backups. An empty value explicitly resets the catalog.
) {
    val summary
        get() =
            "${channels.size} channels · ${zones.size} zones" +
                (satellites?.let { " · ${SatelliteBackup.decode(it).entries.size} satellites" }
                    ?: "")
}

internal object BackupFormat {
    const val VERSION = 3
    const val MAX_BYTES = 12 * 1024 * 1024
    private val strings =
        setOf(
            "frequency",
            "demodMode",
            "lastReceiverV1",
            "lastZoneV1",
            "lastChannelV1",
            "lastDestinationV1",
            "editableBandsV1",
            BandRegionSelection.KEY,
            "bandMemoriesV1",
            "globalChannelOrderV1",
            ZoneSpectrumVisibility.KEY,
            "selectedDecoderV1",
            "acarsPlanV1",
            "acarsFrequency",
            GraphColorPreferences.TRACE_KEY,
            GraphColorPreferences.WATERFALL_KEY,
        )
    private val booleans =
        setOf(
            "fullscreen",
            "blackThemeV1",
            "batteryIndicatorV1",
            "fineDrag",
            "peakSnap",
            "volumeKeysTune",
            MIX_LIVE_RADIO,
            "rfManualV1",
            "autoDisplayLevel",
            "snapGraphTaps",
            "spectrumSmoothing",
            DisplayPreferences.FOCUS_CONTEXT_KEY,
            DisplayPreferences.SNAP_TO_SIGNAL_KEY,
            "squelchEnabled",
            "amAgc",
            "adsbOnlineAircraftInfoV1",
            "rdsEnabledV1",
            "dmrAllowInvalidNmeaChecksumV1",
            "dmrShowUnverifiedFramesV1",
            // component:foxhunt:begin
            // Fox-hunt UI choices only. Hunts and mark coordinates are never backed up.
            FoxHuntPreferences.TONE,
            FoxHuntPreferences.NIGHT,
            FoxHuntPreferences.GUIDE_SEEN,
            // component:foxhunt:end
        )
    private val ints =
        setOf(
            "rate",
            "rfGainIndexV1",
            "nfmBandwidth",
            "amBandwidth",
            "ssbBandwidth",
            "squelchDbfs",
            M17_HISTORY_LIMIT_KEY,
            "dmrSlotV1",
            "dmrColorV1",
            "balloonProfileV1",
            "balloonStorageMiB",
            MAP_MODE_KEY,
        )
    private val floats = setOf("floor", "displayRange", DisplayPreferences.SPLIT_KEY)

    fun supported(key: String) =
        key in strings ||
            key in booleans ||
            key in ints ||
            key in floats ||
            key == "lastSondeHzV1" ||
            key == "aprsFrequencyHzV1" ||
            key == "dmrTargetV1" ||
            (key.startsWith("channelStepV1:") && key.length in 15..94)

    fun read(input: InputStream): ConfigurationBackup {
        val output = java.io.ByteArrayOutputStream()
        val block = ByteArray(8192)
        while (true) {
            val count = input.read(block, 0, minOf(block.size, MAX_BYTES + 1 - output.size()))
            if (count < 0) break
            output.write(block, 0, count)
            require(output.size() <= MAX_BYTES) { "Backup exceeds 12 MiB" }
        }
        val bytes = output.toByteArray()
        require(bytes.size <= MAX_BYTES) { "Backup exceeds 12 MiB" }
        return decode(bytes.toString(Charsets.UTF_8))
    }

    private fun digest(text: String) =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)).joinToString(
            ""
        ) {
            "%02x".format(it)
        }

    fun encode(value: ConfigurationBackup): String {
        val payload =
            JSONObject()
                .put(
                    "channels",
                    JSONArray().apply {
                        value.channels.forEach { c ->
                            put(
                                JSONObject().apply {
                                    put("id", c.id)
                                    put("name", c.name)
                                    put("hz", c.freqHz)
                                    put("mode", c.mode)
                                    put("width", c.bandwidthHz)
                                    put("notes", c.notes)
                                    put("favorite", c.favorite)
                                    put("sql", c.squelchDbfs ?: JSONObject.NULL)
                                    put("gain", c.gainIndex ?: JSONObject.NULL)
                                    put("rate", c.sampleRate ?: JSONObject.NULL)
                                    put("agc", c.agc ?: JSONObject.NULL)
                                    put("legacy", c.legacySnapshot ?: JSONObject.NULL)
                                    put("zoom", c.zoom ?: JSONObject.NULL)
                                    put("decoder", c.decoder ?: JSONObject.NULL)
                                    put("dmrKeyRef", c.dmrKeyRef ?: JSONObject.NULL)
                                }
                            )
                        }
                    },
                )
                .put(
                    "zones",
                    JSONArray().apply {
                        value.zones.forEach { z ->
                            put(
                                JSONObject()
                                    .put("id", z.id)
                                    .put("name", z.name)
                                    .put("order", z.sortOrder)
                            )
                        }
                    },
                )
                .put(
                    "links",
                    JSONArray().apply {
                        value.links.forEach { l ->
                            put(
                                JSONObject()
                                    .put("zone", l.zoneId)
                                    .put("channel", l.channelId)
                                    .put("position", l.position)
                            )
                        }
                    },
                )
                .put("radio", JSONObject(value.radio))
                .put("builtInUsb", value.builtIn)
                .apply {
                    value.preferences?.let { stores ->
                        put(
                            "preferences",
                            JSONObject().apply {
                                stores.forEach { (name, settings) ->
                                    put(name, JSONObject(settings))
                                }
                            },
                        )
                    }
                    value.satellites?.let { put("satellites", it) }
                    value.signalCatalog?.let { put("signalCatalog", it) }
                }
                .toString()
        val result =
            JSONObject()
                .put("format", "Zare configuration")
                .put("version", VERSION)
                .put("appVersion", BuildConfig.VERSION_NAME)
                .put("payload", payload)
                .put("sha256", digest(payload))
                .toString()
        require(result.toByteArray().size <= MAX_BYTES) { "Backup exceeds 12 MiB" }
        decode(result) // Export only a file this version can safely restore.
        return result
    }

    fun decode(text: String): ConfigurationBackup {
        require(text.toByteArray().size <= MAX_BYTES)
        validateDepth(text)
        val envelope = JSONObject(text)
        require(
            envelope.getString("format") == "Zare configuration" &&
                envelope.get("version") in (1..VERSION).toList()
        ) {
            "Unsupported backup version"
        }
        val raw = envelope.getString("payload")
        require(digest(raw) == envelope.getString("sha256")) { "Backup checksum mismatch" }
        validateDepth(raw)
        val p = JSONObject(raw)
        fun array(key: String, limit: Int): List<JSONObject> =
            p.getJSONArray(key).let { a ->
                require(a.length() <= limit)
                List(a.length()) { a.getJSONObject(it) }
            }
        fun JSONObject.nullInt(key: String) = if (isNull(key)) null else getInt(key)
        val channels =
            array("channels", 10000).map { o ->
                ChannelEntity(
                        o.getString("id"),
                        o.getString("name"),
                        o.getLong("hz"),
                        o.getString("mode"),
                        o.getInt("width"),
                        o.getString("notes"),
                        o.getBoolean("favorite"),
                        o.nullInt("sql"),
                        o.nullInt("gain"),
                        o.nullInt("rate"),
                        if (o.isNull("agc")) null else o.getBoolean("agc"),
                        if (o.isNull("legacy")) null else o.getString("legacy"),
                        if (o.isNull("zoom")) null else o.getDouble("zoom").toFloat(),
                        if (o.isNull("decoder")) null else o.getString("decoder"),
                        if (o.isNull("dmrKeyRef")) null else o.getString("dmrKeyRef"),
                    )
                    .also { c ->
                        val model = c.model()
                        require(model.bandwidthHz in Channel.widths(model.mode))
                        c.legacySnapshot?.let { require(StationPresets.decode(it).size == 1) }
                    }
            }
        require(channels.map { it.id }.distinct().size == channels.size) { "Duplicate channel IDs" }
        val zones =
            array("zones", 1000).map { o ->
                val name = validZoneName(o.getString("name"))
                ZoneEntity(o.getString("id"), name, zoneKey(name), o.getInt("order")).also {
                    require(it.id.isNotBlank() && it.id.length <= 80 && it.sortOrder >= 0)
                }
            }
        require(
            zones.map { it.id }.distinct().size == zones.size &&
                zones.map { it.normalizedName }.distinct().size == zones.size
        ) {
            "Duplicate zones"
        }
        val channelIds = channels.map { it.id }.toSet()
        val zoneIds = zones.map { it.id }.toSet()
        val links =
            array("links", 100000).map { o ->
                ZoneChannelEntity(o.getString("zone"), o.getString("channel"), o.getInt("position"))
                    .also {
                        require(
                            it.zoneId in zoneIds && it.channelId in channelIds && it.position >= 0
                        ) {
                            "Invalid zone membership"
                        }
                    }
            }
        require(links.map { it.zoneId to it.channelId }.distinct().size == links.size)
        val preferences = p.getJSONObject("radio")
        require(preferences.length() <= 12000)
        val radio =
            preferences.keys().asSequence().associateWith { key ->
                require(supported(key)) { "Unsupported setting: $key" }
                val v = preferences.get(key)
                when {
                    key in strings -> {
                        require(v is String && v.length <= 2_000_000)
                        v
                    }
                    key in booleans -> {
                        require(v is Boolean)
                        v
                    }
                    key in ints -> {
                        require(v is Number && v.toDouble() == v.toInt().toDouble())
                        v.toInt()
                    }
                    key in floats -> {
                        require(v is Number && v.toFloat().isFinite())
                        v.toFloat()
                    }
                    else -> {
                        require(v is Number && v.toDouble() == v.toLong().toDouble())
                        v.toLong()
                    }
                }
            }
        (radio["lastDestinationV1"] as? String)?.let {
            require(it in listOf("Radio", "Channels", "Satellites", "Library"))
        }
        validateSettings(radio, channelIds, zoneIds)
        val portablePreferences =
            if (p.has("preferences")) BackupPreferences.decode(p.getJSONObject("preferences"))
            else null
        val satellites =
            if (p.has("satellites")) p.getString("satellites").also { SatelliteBackup.decode(it) }
            else null
        val catalog =
            if (p.has("signalCatalog")) {
                val encoded = p.get("signalCatalog")
                require(
                    encoded is String &&
                        encoded.length <= 4 * ((SignalCatalogFile.MAX_BYTES + 2) / 3)
                )
                if (encoded.isNotEmpty())
                    SignalCatalogFile.parse(Base64.getDecoder().decode(encoded))
                encoded
            } else null
        return ConfigurationBackup(
            channels,
            zones,
            links,
            radio,
            p.getBoolean("builtInUsb"),
            portablePreferences,
            satellites,
            catalog,
        )
    }

    internal fun validateDepth(text: String) {
        var depth = 0
        var quoted = false
        var escaped = false
        for (c in text) {
            if (quoted) {
                if (escaped) escaped = false
                else if (c == '\\') escaped = true else if (c == '"') quoted = false
            } else
                when (c) {
                    '"' -> quoted = true
                    '{',
                    '[' -> {
                        depth++
                        require(depth <= 16) { "Backup JSON is too deeply nested" }
                    }
                    '}',
                    ']' -> depth--
                }
        }
    }

    private fun validateSettings(p: Map<String, Any>, channels: Set<String>, zones: Set<String>) {
        p.filterKeys { it in setOf("editableBandsV1", BandRegionSelection.KEY, "bandMemoriesV1", "globalChannelOrderV1") }
            .values
            .forEach { validateDepth(it as String) }
        fun number(key: String, range: LongRange) {
            (p[key] as? Number)?.let { require(it.toLong() in range) { "Invalid $key" } }
        }
        p["lastReceiverV1"]?.let { require(StationPresets.decode(it as String).size == 1) }
        p["frequency"]?.let { FrequencyInput.parseMhz(it as String, FrequencyInput.RADIO_RANGE_HZ) }
        p["demodMode"]?.let { DemodMode.valueOf(it as String) }
        number("rate", 1L..Int.MAX_VALUE.toLong())
        number(M17_HISTORY_LIMIT_KEY, 1L..256L)
        number("dmrSlotV1", 0L..2L)
        number("dmrColorV1", -1L..15L)
        number("balloonProfileV1", 0L..3L)
        number("balloonStorageMiB", 256L..32768L)
        number(MAP_MODE_KEY, 0L..2L)
        number("dmrTargetV1", 0L..16777215L)
        number("aprsFrequencyHzV1", FrequencyInput.RADIO_RANGE_HZ)
        number("rfGainIndexV1", 0L..255L)
        number("squelchDbfs", -100L..-20L)
        p["nfmBandwidth"]?.let { require(it in listOf(12500, 25000)) }
        p["amBandwidth"]?.let { require(it in listOf(6000, 10000, 16000)) }
        p["ssbBandwidth"]?.let { require(it in listOf(2400, 2800, 3200)) }
        p["floor"]?.let { require((it as Float) in -130f..-40f) }
        p["displayRange"]?.let { require((it as Float) in 20f..90f) }
        p[DisplayPreferences.SPLIT_KEY]?.let { require((it as Float) in 0.25f..0.75f) }
        p["selectedDecoderV1"]?.let {
            require(
                it in
                    listOf(
                        "",
                        "RDS",
                        "SSTV",
                        "APRS",
                        "AIS",
                        "ADSB",
                        "RS41",
                        "ISM",
                        "ACARS",
                        "DMR",
                        "YSF",
                        "DSTAR",
                        "M17",
                        "BALLOON",
                    )
            )
        }
        p["acarsPlanV1"]?.let {
            require(
                it == "single" ||
                    dev.carpathian.sdr.core.decoders.acars.AviationPresets.acars.any { plan ->
                        plan.id == it
                    }
            )
        }
        p["acarsFrequency"]?.let { FrequencyInput.parseMhz(it as String) }
        p["lastSondeHzV1"]?.let { require(SondeFrequency.valid(it as Long)) }
        p.filterKeys { it.startsWith("channelStepV1:") }
            .forEach { (k, v) ->
                require(k.removePrefix("channelStepV1:") in channels && v as Long in 1L..1000000L)
            }
        p["globalChannelOrderV1"]?.let { raw ->
            val a = JSONArray(raw as String)
            require(a.length() <= 10000)
            val ids = List(a.length()) { a.getString(it) }
            require(ids.distinct().size == ids.size && ids.all { it in channels })
        }
        p[ZoneSpectrumVisibility.KEY]?.let { raw ->
            require(ZoneSpectrumVisibility.decode(raw as String).all { it in zones })
        }
        p["lastChannelV1"]?.let { require(it == "" || it in channels) }
        p["lastZoneV1"]?.let { require(it == "" || it == "favorites" || it in zones) }
        val bands =
            (p["editableBandsV1"] as? String)?.let(EditableBands::decode) ?: KnownBands.defaults
        EditableBands.validate(bands, (p[BandRegionSelection.KEY] as? String)?.let(BandRegionSelection::decode) ?: BandRegionSelection())
        p["bandMemoriesV1"]?.let { raw ->
            val o = JSONObject(raw as String)
            require(o.length() <= KnownBands.MAX_BANDS)
            o.keys().forEach { id ->
                val memory = o.getJSONObject(id)
                require(id.isNotBlank() && id.length <= 80)
                StationPresets.decode(memory.getString("preset")).single()
                require(memory.getDouble("range") in 20.0..90.0)
                memory.getBoolean("auto")
                memory.getBoolean("snap")
                // Band edits can leave a valid old memory outside the new range.
                // Preserve it; BandMemories already ignores it until it matches again.
            }
        }
    }
}

internal class BackupStore(
    private val context: Context,
    private val db: ChannelDatabase = ChannelDatabase.get(context),
    private val satellites: SatelliteRepository = SatelliteRepository.get(context),
    private val catalogs: SignalCatalogStore = SignalCatalogStore.get(context),
) {
    private val dao
        get() = db.catalog()

    suspend fun hasPending(): Boolean = dao.meta("pendingConfigurationRestore") != null

    suspend fun export(): String =
        db.withTransaction {
            check(dao.meta("pendingConfigurationRestore") == null) {
                "Finish pending restore first"
            }
            val channels = dao.channels()
            val ids = channels.map { it.id }.toSet()
            val radioPreferences = context.getSharedPreferences("radio", 0)
            val prefs =
                radioPreferences.all
                    .filter { (key, _) -> BackupFormat.supported(key) }
                    .toMutableMap()
            // Include the effective default as well as explicit user choices.
            prefs[DisplayPreferences.SNAP_TO_SIGNAL_KEY] =
                DisplayPreferences.snapToSignal(radioPreferences)
            // Deleted identities can remain in historical preferences; don't export dangling
            // references.
            prefs.keys
                .filter {
                    it.startsWith("channelStepV1:") && it.removePrefix("channelStepV1:") !in ids
                }
                .forEach { prefs.remove(it) }
            (prefs["globalChannelOrderV1"] as? String)?.let { raw ->
                val a = JSONArray(raw)
                prefs["globalChannelOrderV1"] =
                    JSONArray(List(a.length()) { a.getString(it) }.filter { it in ids }.distinct())
                        .toString()
            }
            if (prefs["lastChannelV1"] !in ids) prefs.remove("lastChannelV1")
            val zones = dao.zones()
            (prefs[ZoneSpectrumVisibility.KEY] as? String)?.let { raw ->
                prefs[ZoneSpectrumVisibility.KEY] =
                    ZoneSpectrumVisibility.encode(
                        ZoneSpectrumVisibility.decode(raw).intersect(zones.map { it.id }.toSet())
                    )
            }
            if (prefs["lastZoneV1"] !in zones.map { it.id } + "favorites")
                prefs.remove("lastZoneV1")
            BackupFormat.encode(
                ConfigurationBackup(
                    channels,
                    zones,
                    dao.links(),
                    prefs.filterValues { it != null }.mapValues { it.value!! },
                    context.getSharedPreferences("usbBackend", 0).getBoolean("builtIn", true),
                    BackupPreferences.snapshot(context),
                    satellites.backup(),
                    catalogs.backup(),
                )
            )
        }

    suspend fun restore(document: String, selection: RestoreSelection = RestoreSelection()) {
        stageRestore(document, selection)
        recover()
    }

    suspend fun stageRestore(document: String, selection: RestoreSelection = RestoreSelection()) {
        require(selection.parts.isNotEmpty()) { "Select something to restore" }
        val backup = BackupFormat.decode(document)
        requireBackupIdle()
        db.withTransaction {
            check(dao.meta("pendingConfigurationRestore") == null) {
                "Finish pending restore first"
            }
            val resolved =
                if (selection.parts == RestorePart.entries.toSet()) {
                    // Full restore must also recover broken existing radio preferences. Missing
                    // optional sections remain untouched during recovery, including v1 backups.
                    val destination =
                        context.getSharedPreferences("radio", 0).all["lastDestinationV1"] as? String
                    if (
                        backup.preferences == null &&
                            backup.satellites == null &&
                            "lastDestinationV1" !in backup.radio &&
                            destination in listOf("Radio", "Channels", "Satellites", "Library")
                    )
                        backup.copy(
                            radio =
                                backup.radio + ("lastDestinationV1" to requireNotNull(destination))
                        )
                    else backup
                } else selection.apply(BackupFormat.decode(export()), backup)
            // Omit unselected sections rather than replaying a stale snapshot over a background
            // update. Null means no write, and that decision survives journal recovery.
            val value =
                resolved.copy(
                    preferences =
                        backup.preferences.takeIf { RestorePart.SETTINGS in selection.parts },
                    signalCatalog =
                        backup.signalCatalog.takeIf { RestorePart.SETTINGS in selection.parts },
                    satellites =
                        backup.satellites.takeIf { RestorePart.SATELLITES in selection.parts },
                )
            val resolvedDocument = BackupFormat.encode(value)
            db.openHelper.writableDatabase.execSQL("DELETE FROM zone_channels")
            db.openHelper.writableDatabase.execSQL("DELETE FROM zones")
            value.channels.forEach { dao.channel(it) }
            val keep = value.channels.map { it.id }.toSet()
            dao.channels()
                .map { it.id }
                .filter { it !in keep }
                .chunked(500)
                .forEach { dao.deleteChannels(it) }
            value.zones.forEach { dao.zone(it) }
            value.links.forEach { dao.link(it) }
            dao.meta(CatalogMeta("legacyImported", "1"))
            dao.meta(CatalogMeta("revision", UUID.randomUUID().toString()))
            val chunks = buildList {
                var start = 0
                while (start < resolvedDocument.length) {
                    var end = minOf(start + 65536, resolvedDocument.length)
                    if (
                        end < resolvedDocument.length &&
                            Character.isHighSurrogate(resolvedDocument[end - 1]) &&
                            Character.isLowSurrogate(resolvedDocument[end])
                    )
                        end--
                    add(resolvedDocument.substring(start, end))
                    start = end
                }
            }
            chunks.forEachIndexed { index, chunk ->
                dao.meta(CatalogMeta("configurationRestoreChunk:$index", chunk))
            }
            dao.meta(CatalogMeta("pendingConfigurationRestore", chunks.size.toString()))
        }
    }

    private suspend fun pendingDocument(): String? {
        val marker = dao.meta("pendingConfigurationRestore") ?: return null
        val count = marker.toInt()
        require(count in 1..(BackupFormat.MAX_BYTES / 65536 + 1)) { "Invalid restore journal" }
        return buildString {
            for (index in 0 until count) append(
                dao.meta("configurationRestoreChunk:$index") ?: error("Incomplete restore journal")
            )
        }
    }

    @android.annotation.SuppressLint("UseKtx")
    suspend fun recover(): Boolean =
        db.withTransaction {
            val document = pendingDocument() ?: return@withTransaction false
            requireBackupIdle()
            val value = BackupFormat.decode(document)
            value.satellites?.let { satellites.restoreBackup(it) }
            value.signalCatalog?.let { catalogs.restore(it) }
            value.preferences?.let { BackupPreferences.restore(context, it) }
            val radio = context.getSharedPreferences("radio", 0)
            val edit = radio.edit()
            radio.all.keys.filter(BackupFormat::supported).forEach { edit.remove(it) }
            value.radio.forEach { (key, v) ->
                when (v) {
                    is String -> edit.putString(key, v)
                    is Int -> edit.putInt(key, v)
                    is Long -> edit.putLong(key, v)
                    is Float -> edit.putFloat(key, v)
                    is Boolean -> edit.putBoolean(key, v)
                    else -> error("Unsupported preference")
                }
            }
            edit.putString("configurationRestoreRevision", UUID.randomUUID().toString())
            check(edit.commit()) { "Cannot restore settings; retry restore" }
            M17Runtime.restore(radio)
            YsfRuntime.restore(radio)
            DstarRuntime.restore(radio)
            check(
                context
                    .getSharedPreferences("usbBackend", 0)
                    .edit()
                    .putBoolean("builtIn", value.builtIn)
                    .commit()
            ) {
                "Cannot restore USB setting; retry restore"
            }
            db.openHelper.writableDatabase.execSQL(
                "DELETE FROM catalog_meta WHERE `key`='pendingConfigurationRestore' OR `key` LIKE 'configurationRestoreChunk:%'"
            )
            true
        }
}
