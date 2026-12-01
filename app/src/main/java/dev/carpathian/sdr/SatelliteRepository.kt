package dev.carpathian.sdr

import android.content.Context
import android.util.AtomicFile
import com.google.gson.Gson
import dev.carpathian.sdr.core.satellite.*
import dev.carpathian.sdr.core.satellite.pointing.PointingSettings
import java.io.File
import java.time.Instant
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.OkHttpClient
import okhttp3.Request

internal data class SatelliteData(
    val observer: Observer? = null,
    val minimumElevation: Double = 10.0,
    val predictionHours: Int = 24,
    val autoUpdate: Boolean = false,
    val entries: List<SatelliteEntry> = emptyList(),
    val status: String = "Add a catalogue number or import orbital elements",
    val selectedCatalogNumber: Int? = null,
    val selectedProfileId: String? = null,
    val passReminders: List<PassReminderOverride>? = null,
    val receiveCatalogVersion: Int = 0,
    val pointing: PointingSettings? = null,
)

internal data class RemovedSatellite(
    val entry: SatelliteEntry,
    val index: Int,
    val reminders: List<PassReminderOverride>,
)

/**
 * One serialized, bounded data owner. Only explicit configuration export includes observer and
 * receive settings.
 */
@android.annotation.SuppressLint(
    "ApplySharedPref",
    "UseKtx",
) // Durable reservations must finish before HTTP.
internal class SatelliteRepository(
    context: Context,
    private val fetch: ((Request) -> okhttp3.Response)? = null,
    private val storageName: String = "satellites-v1",
) {
    private val app = context.applicationContext
    private val disk = AtomicFile(File(app.filesDir, "$storageName.json"))
    private val cooldown = app.getSharedPreferences("$storageName-downloads", 0)
    private val mutex = Mutex()
    private val gson = Gson()
    private val mutable = MutableStateFlow(SatelliteData())
    val state = mutable.asStateFlow()
    private val client =
        OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .callTimeout(30, TimeUnit.SECONDS)
            .build()
    private var loaded = false

    suspend fun load() =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                if (loaded) return@withLock
                loaded = true
                mutable.value = mutable.value.copy(receiveCatalogVersion = 1)
                if (disk.baseFile.exists() || File(disk.baseFile.path + ".bak").exists())
                    runCatching {
                            require(disk.baseFile.length() <= 2_000_000)
                            val parsed =
                                gson.fromJson(
                                    disk.openRead().bufferedReader().use { it.readText() },
                                    SatelliteData::class.java,
                                )
                            require(
                                parsed.entries.size <= OrbitImport.MAX_SATELLITES &&
                                    parsed.minimumElevation in 0.0..89.0 &&
                                    parsed.predictionHours in 1..168
                            )
                            parsed.observer?.let {
                                Observer(it.latitude, it.longitude, it.altitudeM)
                            }
                            parsed.entries.forEach { e ->
                                SatelliteEntry(
                                    e.catalogNumber,
                                    e.name,
                                    e.favorite,
                                    e.orbit?.copy(),
                                    e.profiles.map { it.copy() },
                                    e.minimumElevation,
                                    e.notificationMinutes,
                                )
                                require(e.profiles.size <= 32)
                                require(
                                    e.orbit?.catalogNumber?.let { it == e.catalogNumber } ?: true
                                )
                            }
                            require(
                                parsed.entries.distinctBy { it.catalogNumber }.size ==
                                    parsed.entries.size
                            )
                            parsed.passReminders.orEmpty().forEach { it.copy() }
                            parsed.pointing?.copy()
                            val upgraded = upgradeSatelliteReceiveProfiles(parsed)
                            if (upgraded != parsed) save(upgraded) else mutable.value = parsed
                        }
                        .onFailure {
                            mutable.value =
                                SatelliteData(
                                    status = "Saved satellite data unavailable: ${it.message}"
                                )
                        }
            }
        }

    suspend fun backup(): String {
        load()
        return mutex.withLock {
            check(!mutable.value.status.startsWith("Saved satellite data unavailable:")) {
                mutable.value.status
            }
            SatelliteBackup.encode(mutable.value)
        }
    }

    suspend fun restoreBackup(raw: String) =
        withContext(Dispatchers.IO) {
            val data = SatelliteBackup.decode(raw)
            mutex.withLock {
                RadioService.satellites.disarm("Configuration restored")
                save(data)
                loaded = true
                SatelliteUpdateJob.schedule(app, data.autoUpdate)
            }
        }

    private fun save(data: SatelliteData) {
        val bytes = gson.toJson(data).toByteArray(Charsets.UTF_8)
        require(bytes.size <= 2_000_000)
        val stream = disk.startWrite()
        try {
            stream.write(bytes)
            disk.finishWrite(stream)
        } catch (e: Exception) {
            disk.failWrite(stream)
            throw e
        }
        val prior = mutable.value
        mutable.value = data
        if (
            prior.entries != data.entries ||
                prior.observer != data.observer ||
                prior.minimumElevation != data.minimumElevation ||
                prior.passReminders != data.passReminders
        )
            SatelliteReminders.request(app)
    }

    suspend fun pointing(settings: PointingSettings) = updatePointing { settings }

    suspend fun updatePointing(update: (PointingSettings) -> PointingSettings) =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val next = update(mutable.value.pointing ?: PointingSettings())
                next.copy()
                save(mutable.value.copy(pointing = next))
            }
        }

    suspend fun observer(value: Observer, elevation: Double, hours: Int) =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                require(elevation.isFinite() && elevation in 0.0..89.0 && hours in 1..168)
                if (mutable.value.observer != value)
                    RadioService.satellites.disarm("Observer changed")
                save(
                    mutable.value.copy(
                        observer = value,
                        minimumElevation = elevation,
                        predictionHours = hours,
                    )
                )
            }
        }

    suspend fun add(cat: Int) =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val s = mutable.value
                require(s.entries.size < OrbitImport.MAX_SATELLITES)
                require(s.entries.none { it.catalogNumber == cat }) { "Satellite already added" }
                save(
                    s.copy(
                        entries =
                            s.entries +
                                SatelliteEntry(
                                    cat,
                                    if (cat == 25544) "ISS (ZARYA)" else "NORAD $cat",
                                    favorite = true,
                                    profiles =
                                        if (cat == 25544) SatelliteExamples.issProfiles()
                                        else emptyList(),
                                )
                    )
                )
            }
        }

    suspend fun remove(cat: Int): RemovedSatellite? =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val current = mutable.value
                val index = current.entries.indexOfFirst { it.catalogNumber == cat }
                if (index < 0) return@withLock null
                val remaining = current.entries.toMutableList()
                val removed = remaining.removeAt(index)
                val reminders = current.passReminders.orEmpty()
                val next = remaining.getOrNull(index) ?: remaining.lastOrNull()
                val selected = current.selectedCatalogNumber == cat
                save(
                    current.copy(
                        entries = remaining,
                        passReminders = reminders.filterNot { it.catalogNumber == cat },
                        selectedCatalogNumber =
                            if (selected) next?.catalogNumber else current.selectedCatalogNumber,
                        selectedProfileId =
                            if (selected) next?.profiles?.firstOrNull()?.id
                            else current.selectedProfileId,
                        status = "Removed ${removed.name}",
                    )
                )
                RadioService.satellites.catalogEntryRemoved(cat)
                RemovedSatellite(removed, index, reminders.filter { it.catalogNumber == cat })
            }
        }

    suspend fun undoRemove(removed: RemovedSatellite) =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val current = mutable.value
                require(current.entries.none { it.catalogNumber == removed.entry.catalogNumber }) {
                    "Satellite already added"
                }
                require(current.entries.size < OrbitImport.MAX_SATELLITES) {
                    "Satellite catalog is full"
                }
                val entries = current.entries.toMutableList()
                entries.add(removed.index.coerceAtMost(entries.size), removed.entry)
                val reminders = current.passReminders.orEmpty() + removed.reminders
                require(reminders.size <= 2048) { "Pass reminder limit reached" }
                save(
                    current.copy(
                        entries = entries,
                        passReminders = reminders,
                        status = "Restored ${removed.entry.name}",
                    )
                )
            }
        }

    suspend fun select(cat: Int, profileId: String?) =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val current = mutable.value
                val entry =
                    current.entries.firstOrNull { it.catalogNumber == cat } ?: return@withLock
                val id =
                    entry.profiles.firstOrNull { it.id == profileId }?.id
                        ?: entry.profiles.firstOrNull()?.id
                if (current.selectedCatalogNumber != cat || current.selectedProfileId != id)
                    save(current.copy(selectedCatalogNumber = cat, selectedProfileId = id))
            }
        }

    suspend fun minimum(elevation: Double) =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                require(elevation.isFinite() && elevation in 0.0..89.0)
                save(mutable.value.copy(minimumElevation = elevation))
            }
        }

    suspend fun satelliteOptions(cat: Int, minimum: Double?, minutes: List<Int>) =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                require(minutes.all { it in ReminderPolicy.LEADS })
                save(
                    mutable.value.copy(
                        entries =
                            mutable.value.entries.map {
                                if (it.catalogNumber == cat)
                                    it.copy(
                                        minimumElevation = minimum,
                                        notificationMinutes = minutes.distinct().sorted(),
                                    )
                                else it
                            }
                    )
                )
            }
        }

    suspend fun passReminder(cat: Int, aos: Instant, minutes: List<Int>?, profile: String?) =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                if (mutable.value.entries.none { it.catalogNumber == cat }) return@withLock
                val old =
                    mutable.value.passReminders.orEmpty().filterNot {
                        it.catalogNumber == cat &&
                            kotlin.math.abs(
                                java.time.Duration.between(Instant.parse(it.aosUtc), aos).seconds
                            ) <= ReminderPolicy.MATCH_SECONDS
                    }
                val fresh =
                    old.filter { Instant.parse(it.aosUtc) > Instant.now().minusSeconds(86400) }
                require(fresh.size < 2048)
                save(
                    mutable.value.copy(
                        passReminders =
                            fresh +
                                if (minutes == null) emptyList()
                                else
                                    listOf(
                                        PassReminderOverride(cat, aos.toString(), minutes, profile)
                                    )
                    )
                )
            }
        }

    suspend fun favorite(cat: Int) =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                save(
                    mutable.value.copy(
                        entries =
                            mutable.value.entries.map {
                                if (it.catalogNumber == cat) it.copy(favorite = !it.favorite)
                                else it
                            }
                    )
                )
            }
        }

    suspend fun profile(cat: Int, profile: SatelliteProfile) =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                RadioService.satellites.disarm("Radio profile changed")
                save(
                    mutable.value.copy(
                        entries =
                            mutable.value.entries.map { e ->
                                if (e.catalogNumber == cat) {
                                    require(
                                        e.profiles.size < 32 ||
                                            e.profiles.any { it.id == profile.id }
                                    )
                                    e.copy(
                                        profiles =
                                            if (e.profiles.any { it.id == profile.id })
                                                e.profiles.map {
                                                    if (it.id == profile.id) profile else it
                                                }
                                            else e.profiles + profile
                                    )
                                } else e
                            }
                    )
                )
            }
        }

    private fun merge(rows: List<OrbitElements>): SatelliteData {
        val entries = mutable.value.entries.associateBy { it.catalogNumber }.toMutableMap()
        rows.forEach { row ->
            val old = entries[row.catalogNumber]
            entries[row.catalogNumber] =
                old?.copy(name = row.name, orbit = row)
                    ?: SatelliteEntry(
                        row.catalogNumber,
                        row.name,
                        true,
                        row,
                        if (row.catalogNumber == 25544) SatelliteExamples.issProfiles()
                        else emptyList(),
                    )
        }
        require(entries.size <= OrbitImport.MAX_SATELLITES)
        return mutable.value.copy(
            entries = entries.values.toList(),
            status = "Updated ${rows.size} orbit(s)",
        )
    }

    suspend fun importText(text: String) =
        withContext(Dispatchers.IO) {
            val rows = OrbitImport.parse(text, "User import", Instant.now())
            mutex.withLock {
                RadioService.satellites.disarm("Orbital elements replaced")
                save(merge(rows))
            }
        }

    fun nextUpdate(cat: Int) = cooldown.getLong("next:$cat", 0)

    fun blocked() = cooldown.getString("blocked", null)

    suspend fun autoUpdate(enabled: Boolean) =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                save(mutable.value.copy(autoUpdate = enabled))
                SatelliteUpdateJob.schedule(app, enabled)
            }
        }

    /** Explicit human recovery only; still honors every persisted dataset deadline. */
    suspend fun resumeDownloads() =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                check(cooldown.edit().remove("blocked").commit())
                mutable.update { it.copy(status = "Downloads resumed; dataset cooldowns remain") }
            }
        }

    suspend fun refresh(cat: Int, now: Instant = Instant.now()) =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                require(mutable.value.entries.any { it.catalogNumber == cat })
                val blocked = blocked()
                check(blocked == null) {
                    "Downloads paused: $blocked. Review connection/provider before Resume."
                }
                val boot =
                    android.provider.Settings.Global.getInt(
                        app.contentResolver,
                        android.provider.Settings.Global.BOOT_COUNT,
                        -1,
                    )
                val elapsed = android.os.SystemClock.elapsedRealtime()
                if (boot >= 0 && cooldown.contains("next:$cat")) {
                    val sameBoot = cooldown.getInt("boot:$cat", -1) == boot
                    val monotonicDeadline =
                        if (sameBoot) cooldown.getLong("elapsed:$cat", 0) else 7200000L
                    check(elapsed >= monotonicDeadline) {
                        "Orbital update cooldown has not elapsed; wall-clock changes cannot bypass it"
                    }
                }
                check(now.toEpochMilli() >= nextUpdate(cat)) {
                    "Next update: ${Instant.ofEpochMilli(nextUpdate(cat))}"
                }
                // Commit before issuing HTTP; recreation, cancellation and failure cannot bypass
                // this reservation.
                check(
                    cooldown
                        .edit()
                        .putLong("next:$cat", now.plusSeconds(7200).toEpochMilli())
                        .putInt("boot:$cat", boot)
                        .putLong("elapsed:$cat", elapsed + 7200000L)
                        .commit()
                )
                try {
                    val request =
                        Request.Builder()
                            .url(
                                "https://celestrak.org/NORAD/elements/gp.php?CATNR=$cat&FORMAT=JSON"
                            )
                            .header(
                                "User-Agent",
                                "Zare/${BuildConfig.VERSION_NAME} satellite receiver",
                            )
                            .build()
                    (fetch?.invoke(request) ?: client.newCall(request).execute()).use { response ->
                        if (response.code != 200) {
                            val retry =
                                response.header("Retry-After")?.let { value ->
                                    value.toLongOrNull()?.let {
                                        now.plusSeconds(it.coerceIn(0, 30 * 86400)).toEpochMilli()
                                    }
                                        ?: runCatching {
                                                java.time.ZonedDateTime.parse(
                                                        value,
                                                        java.time.format.DateTimeFormatter
                                                            .RFC_1123_DATE_TIME,
                                                    )
                                                    .toInstant()
                                                    .toEpochMilli()
                                            }
                                            .getOrNull()
                                }
                            check(
                                cooldown
                                    .edit()
                                    .putString("blocked", "HTTP ${response.code}")
                                    .putLong("next:$cat", maxOf(nextUpdate(cat), retry ?: 0))
                                    .commit()
                            )
                            error("HTTP ${response.code}; automatic requests stopped")
                        }
                        val body = requireNotNull(response.body)
                        require(body.contentLength() <= OrbitImport.MAX_BYTES)
                        val bytes =
                            body.byteStream().use { input ->
                                val out = java.io.ByteArrayOutputStream()
                                val buffer = ByteArray(8192)
                                while (true) {
                                    val count = input.read(buffer)
                                    if (count < 0) break
                                    require(out.size() + count <= OrbitImport.MAX_BYTES) {
                                        "Provider response exceeds 1 MB"
                                    }
                                    out.write(buffer, 0, count)
                                }
                                out.toByteArray()
                            }
                        require(bytes.size <= OrbitImport.MAX_BYTES) {
                            "Provider response exceeds 1 MB"
                        }
                        val rows =
                            OrbitImport.parse(
                                bytes.toString(Charsets.UTF_8),
                                "CelesTrak GP JSON",
                                now,
                            )
                        require(rows.size == 1 && rows.single().catalogNumber == cat) {
                            "Provider catalogue mismatch"
                        }
                        RadioService.satellites.disarm("Orbital elements refreshed")
                        save(merge(rows))
                    }
                } catch (e: Exception) {
                    // No transport/parse/server retry loop; one explicit Resume is needed after
                    // review.
                    if (blocked() == null)
                        cooldown
                            .edit()
                            .putString("blocked", e.message ?: "Download failed")
                            .commit()
                    mutable.update {
                        it.copy(status = "Download failed; valid cache retained: ${e.message}")
                    }
                    throw e
                }
            }
        }

    companion object {
        @android.annotation.SuppressLint("StaticFieldLeak") // Only applicationContext is retained.
        @Volatile
        private var instance: SatelliteRepository? = null

        fun get(context: Context): SatelliteRepository =
            instance
                ?: synchronized(this) {
                    instance ?: SatelliteRepository(context).also { instance = it }
                }
    }
}
