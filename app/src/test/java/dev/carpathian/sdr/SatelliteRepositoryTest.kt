package dev.carpathian.sdr

import dev.carpathian.sdr.core.satellite.*
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class SatelliteRepositoryTest {
    private val json =
        """[{"NORAD_CAT_ID":123456,"OBJECT_NAME":"Fixture","EPOCH":"2026-11-12T00:00:00","MEAN_MOTION":15.1,"ECCENTRICITY":0.001,"INCLINATION":51.6,"RA_OF_ASC_NODE":12.3,"ARG_OF_PERICENTER":40.0,"MEAN_ANOMALY":30.0,"BSTAR":0.0001}]"""
    private val now = Instant.parse("2026-11-12T10:00:00Z")

    @Test
    fun removeAndUndoSatellitePreserveOtherEntriesAndTheirAlerts() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val name = "remove-${UUID.randomUUID()}"
        val repo = SatelliteRepository(context, storageName = name)
        repo.load()
        repo.add(25544)
        repo.add(123456)
        repo.select(25544, "iss-sstv")
        val aos = Instant.now().plusSeconds(86400)
        repo.satelliteOptions(25544, 14.0, listOf(30))
        repo.passReminder(25544, aos, listOf(120), "iss-sstv")
        repo.passReminder(123456, aos, listOf(30), null)
        val before = repo.state.value
        val deleted = requireNotNull(repo.remove(25544))
        repo.passReminder(25544, aos, listOf(30), null)
        val after = SatelliteBackup.decode(repo.backup())
        assertEquals(listOf(123456), after.entries.map { it.catalogNumber })
        assertEquals(123456, after.selectedCatalogNumber)
        assertNull(after.selectedProfileId)
        assertEquals(listOf(123456), after.passReminders.orEmpty().map { it.catalogNumber })
        repo.undoRemove(deleted)
        assertEquals(before.entries, repo.state.value.entries)
        assertEquals(
            before.passReminders.orEmpty().toSet(),
            repo.state.value.passReminders.orEmpty().toSet(),
        )
        repo.remove(25544)
        repo.remove(123456)
        val reopened = SatelliteRepository(context, storageName = name)
        reopened.load()
        val empty = SatelliteBackup.decode(reopened.backup())
        assertTrue(empty.entries.isEmpty())
        assertTrue(empty.passReminders.orEmpty().isEmpty())
        assertNull(empty.selectedCatalogNumber)
        reopened.add(25544)
        assertTrue(reopened.state.value.entries.single().notificationMinutes.orEmpty().isEmpty())
    }

    @Test
    fun legacyReceiveProfileMigrationPersistsAndDoesNotResurrectDeletion() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val name = "profile-migration-${UUID.randomUUID()}"
        val custom = SatelliteProfile("iss-sstv", "Custom name", 145812345, decoder = "SSTV")
        val old =
            SatelliteData(
                entries = listOf(SatelliteEntry(25544, "ISS", profiles = listOf(custom))),
                selectedCatalogNumber = 25544,
                selectedProfileId = custom.id,
            )
        val file = java.io.File(context.filesDir, "$name.json")
        file.writeText(
            com.google.gson.Gson().toJson(old).replace(",\"receiveCatalogVersion\":0", "")
        )
        val first = SatelliteRepository(context, storageName = name)
        first.load()
        assertEquals(4, first.state.value.entries.single().profiles.size)
        assertEquals(custom, first.state.value.entries.single().profiles.first())
        assertEquals(custom.id, first.state.value.selectedProfileId)
        val migrated = com.google.gson.Gson().fromJson(file.readText(), SatelliteData::class.java)
        assertEquals(1, migrated.receiveCatalogVersion)
        val deleted =
            migrated.copy(entries = migrated.entries.map { it.copy(profiles = listOf(custom)) })
        file.writeText(com.google.gson.Gson().toJson(deleted))
        val restarted = SatelliteRepository(context, storageName = name)
        restarted.load()
        assertEquals(listOf(custom), restarted.state.value.entries.single().profiles)
    }

    @Test
    fun concurrentRequestsPersistentCooldownAndNoCoordinatesSent() = runBlocking {
        val name = "test-${UUID.randomUUID()}"
        val calls = AtomicInteger()
        val context = RuntimeEnvironment.getApplication()
        android.provider.Settings.Global.putInt(
            context.contentResolver,
            android.provider.Settings.Global.BOOT_COUNT,
            7,
        )
        fun repository() =
            SatelliteRepository(
                context,
                { request ->
                    calls.incrementAndGet()
                    assertEquals(
                        "https://celestrak.org/NORAD/elements/gp.php?CATNR=123456&FORMAT=JSON",
                        request.url.toString(),
                    )
                    Response.Builder()
                        .request(request)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(json.toResponseBody())
                        .build()
                },
                name,
            )
        val first = repository()
        first.load()
        first.add(123456)
        first.observer(Observer(41.1, -8.6, 50.0), 10.0, 24)
        val jobs =
            (1..2).map { async(Dispatchers.Default) { runCatching { first.refresh(123456, now) } } }
        assertEquals(1, jobs.map { it.await() }.count { it.isSuccess })
        assertEquals(1, calls.get())
        val restarted = repository()
        restarted.load()
        assertEquals(now.plusSeconds(7200).toEpochMilli(), restarted.nextUpdate(123456))
        assertTrue(runCatching { restarted.refresh(123456, now.plusSeconds(7199)) }.isFailure)
        assertEquals(1, calls.get())
        assertTrue(runCatching { restarted.refresh(123456, now.plusSeconds(86400)) }.isFailure)
        assertEquals(1, calls.get())
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofHours(2))
        restarted.refresh(123456, now.plusSeconds(7200))
        assertEquals(2, calls.get())
    }

    @Test
    fun failuresRetainCacheStopFurtherRequestsAndHonorRetryAfter() = runBlocking {
        for (code in listOf(403, 429, 500)) {
            val context = RuntimeEnvironment.getApplication()
            val name = "test-${UUID.randomUUID()}"
            val calls = AtomicInteger()
            fun repository() =
                SatelliteRepository(
                    context,
                    { request ->
                        calls.incrementAndGet()
                        Response.Builder()
                            .request(request)
                            .protocol(Protocol.HTTP_1_1)
                            .code(code)
                            .message("Error")
                            .header("Retry-After", "10800")
                            .body("error".toResponseBody())
                            .build()
                    },
                    name,
                )
            val r = repository()
            r.load()
            r.importText(json)
            val cached = r.state.value.entries.single().orbit
            assertTrue(runCatching { r.refresh(123456, now) }.isFailure)
            assertEquals(cached, r.state.value.entries.single().orbit)
            assertEquals(now.plusSeconds(10800).toEpochMilli(), r.nextUpdate(123456))
            val restarted = repository()
            restarted.load()
            assertTrue(runCatching { restarted.refresh(123456, now.plusSeconds(86400)) }.isFailure)
            assertEquals(1, calls.get())
            restarted.resumeDownloads()
            assertTrue(runCatching { restarted.refresh(123456, now.plusSeconds(1)) }.isFailure)
            assertEquals(1, calls.get())
        }
    }

    @Test
    fun userProfilesSurviveRefreshAndBadImportIsAtomic() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val name = "test-${UUID.randomUUID()}"
        val r = SatelliteRepository(context, storageName = name)
        r.load()
        r.importText(json)
        val profile =
            SatelliteProfile(label = "User profile", downlinkHz = 145800000, decoder = "SSTV")
        r.profile(123456, profile)
        r.select(123456, profile.id)
        r.importText(json.replace("Fixture", "Refreshed name"))
        assertEquals(profile, r.state.value.entries.single().profiles.single())
        val prior = r.state.value
        assertTrue(runCatching { r.importText(json.replace("15.1", "NaN")) }.isFailure)
        assertEquals(prior, r.state.value)
        val restored = SatelliteRepository(context, storageName = name)
        restored.load()
        assertEquals(profile, restored.state.value.entries.single().profiles.single())
        assertEquals(123456, restored.state.value.selectedCatalogNumber)
        assertEquals(profile.id, restored.state.value.selectedProfileId)
        assertFalse(RadioService.satellites.state.value.armed)
        assertFalse(RadioService.radio.state.value.running)
    }

    @Test
    fun continuousSelectionIsNarrowAndManualRetuneStillRetires() {
        var enabled = false
        var changes = 0
        val selection =
            DecoderSelection(mapOf("SSTV" to DecoderSwitch({ enabled }, { enabled = it })))
        selection.onExplicitChange = { changes++ }
        val tuning = DecoderTuning(145800000, 1024000, dev.carpathian.sdr.core.DemodMode.NFM)
        selection.setEnabled("SSTV", true, tuning)
        val tracked = tuning.copy(frequencyHz = 145803000)
        selection.trackedTuning = { it == tracked }
        selection.receiverChanged(tracked)
        assertTrue(enabled)
        assertEquals(1, changes)
        selection.trackedTuning = null
        selection.receiverChanged(tracked)
        assertTrue(enabled)
        selection.receiverChanged(tracked.copy(frequencyHz = 145804000))
        assertFalse(enabled)
        assertEquals(2, changes)
    }

    @Test
    fun elevationAndReminderOverridesRoundTripIndependentlyOfGlobalFilter() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val name = "test-${UUID.randomUUID()}"
        val repository = SatelliteRepository(context, storageName = name)
        repository.load()
        repository.importText(json)
        repository.minimum(20.0)
        repository.satelliteOptions(123456, 45.0, listOf(30, 60, 120, 1440))
        val aos = Instant.now().plusSeconds(172800)
        repository.passReminder(123456, aos, listOf(30), null)
        repository.minimum(30.0)
        val restarted = SatelliteRepository(context, storageName = name)
        restarted.load()
        assertEquals(30.0, restarted.state.value.minimumElevation, 0.0)
        val satellite = restarted.state.value.entries.single()
        assertEquals(
            45.0,
            satellite.effectiveElevation(restarted.state.value.minimumElevation),
            0.0,
        )
        assertEquals(listOf(30, 60, 120, 1440), satellite.notificationMinutes)
        assertEquals(listOf(30), restarted.state.value.passReminders!!.single().minutes)
        repository.satelliteOptions(123456, null, emptyList())
        assertEquals(
            30.0,
            repository.state.value.entries
                .single()
                .effectiveElevation(repository.state.value.minimumElevation),
            0.0,
        )
    }
}
