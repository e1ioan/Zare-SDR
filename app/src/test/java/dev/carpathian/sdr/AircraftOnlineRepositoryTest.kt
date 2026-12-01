package dev.carpathian.sdr

import android.content.Context
import android.graphics.Bitmap
import android.os.Looper
import java.io.ByteArrayOutputStream
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.*
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class AircraftOnlineRepositoryTest {
    private val app
        get() = RuntimeEnvironment.getApplication()

    private val clock = AtomicLong(0)
    private val requests = AtomicInteger()
    private val owners = mutableListOf<AircraftOnlineRepository>()

    private fun json(hex: String) =
        """{"response":{"aircraft":{"mode_s":"$hex","registration":"G-TEST","type":"Test","registered_owner":"Owner"}}}"""

    private fun response(
        request: Request,
        code: Int = 200,
        text: String = json(request.url.pathSegments.last()),
        retry: String? = null,
    ): Response =
        Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message("Test")
            .body(text.toResponseBody())
            .apply { retry?.let { header("Retry-After", it) } }
            .build()

    private fun repository(
        handler: (Request) -> Response = { response(it) }
    ): AircraftOnlineRepository {
        val client =
            OkHttpClient.Builder()
                .addInterceptor { chain ->
                    requests.incrementAndGet()
                    handler(chain.request())
                }
                .build()
        return AircraftOnlineRepository(app, client, clock::get, spacingMillis = 0).also {
            owners += it
        }
    }

    @Before
    fun clear() {
        app.getSharedPreferences("radio", Context.MODE_PRIVATE)
            .edit()
            .remove(AircraftOnlineRepository.ENABLED_KEY)
            .commit()
    }

    @After
    fun close() {
        owners.forEach { it.close() }
    }

    @Test
    fun offByDefaultAndInvalidIcaoNeverRequestsNetwork() = runBlocking {
        val repo = repository()
        assertFalse(repo.settings.value.enabled)
        assertEquals(AircraftLookup.Disabled, repo.lookup("ABC123"))
        repo.setEnabled(true)
        assertEquals(AircraftLookup.NotFound, repo.lookup("../abc"))
        assertEquals(0, requests.get())
    }

    @Test
    fun oneLookupPerIcaoUntilPositiveCacheExpires() = runBlocking {
        val repo = repository()
        repo.setEnabled(true)
        assertTrue(repo.lookup("abc123") is AircraftLookup.Found)
        assertEquals(repo.lookup("ABC123"), repo.lookup("abc123"))
        assertEquals(1, requests.get())
        clock.set(86_400_001)
        assertTrue(repo.lookup("ABC123") is AircraftLookup.Found)
        assertEquals(2, requests.get())
    }

    @Test
    fun concurrentSelectionsCoalesceThroughTheCache() = runBlocking {
        val repo = repository()
        repo.setEnabled(true)
        val results =
            (1..20).map { async(Dispatchers.Default) { repo.lookup("ABC123") } }.awaitAll()
        assertTrue(results.all { it is AircraftLookup.Found })
        assertEquals(1, requests.get())
    }

    @Test
    fun notFoundHasAnIndependentNegativeTtl() = runBlocking {
        val repo = repository { response(it, 404, "") }
        repo.setEnabled(true)
        repeat(2) { assertEquals(AircraftLookup.NotFound, repo.lookup("ABC123")) }
        assertEquals(1, requests.get())
        clock.set(3_600_001)
        assertEquals(AircraftLookup.NotFound, repo.lookup("ABC123"))
        assertEquals(2, requests.get())
    }

    @Test
    fun malformedOrMismatchedResultsNeverBecomeAircraftData() = runBlocking {
        val repo = repository { response(it, text = json("DEF456")) }
        repo.setEnabled(true)
        assertTrue(repo.lookup("ABC123") is AircraftLookup.Unavailable)
        assertTrue(repo.lookup("ABC123") is AircraftLookup.Unavailable)
        assertEquals(1, requests.get())
        clock.set(60_001)
        repo.lookup("ABC123")
        assertEquals(2, requests.get())
    }

    @Test
    fun cacheHasABoundedAircraftCount() = runBlocking {
        val repo = repository()
        repo.setEnabled(true)
        for (id in 1..130) assertTrue(repo.lookup("%06X".format(id)) is AircraftLookup.Found)
        assertEquals(130, requests.get())
        repo.lookup("000082")
        assertEquals(130, requests.get())
        repo.lookup("000001")
        assertEquals(131, requests.get())
    }

    @Test
    fun numericRetryAfterAppliesAcrossAircraftAndExplicitRetries() = runBlocking {
        val repo = repository { response(it, if (requests.get() == 1) 429 else 200, retry = "120") }
        repo.setEnabled(true)
        assertTrue(repo.lookup("ABC123") is AircraftLookup.Unavailable)
        repo.lookup("DEF456", refresh = true)
        assertEquals(1, requests.get())
        clock.set(120_001)
        assertTrue(repo.lookup("DEF456", refresh = true) is AircraftLookup.Found)
        assertEquals(2, requests.get())
    }

    @Test
    fun httpDateRetryAfterAlsoPreventsEarlyRequests() = runBlocking {
        val date =
            DateTimeFormatter.RFC_1123_DATE_TIME.format(
                Instant.now().plusSeconds(120).atZone(ZoneOffset.UTC)
            )
        val repo = repository { response(it, if (requests.get() == 1) 429 else 200, retry = date) }
        repo.setEnabled(true)
        repo.lookup("ABC123")
        clock.set(61_000)
        repo.lookup("DEF456")
        assertEquals(1, requests.get())
        clock.set(121_000)
        assertTrue(repo.lookup("DEF456", refresh = true) is AircraftLookup.Found)
    }

    @Test
    fun disablingCancelsAndDiscardsAnInFlightResultAcrossReenable() = runBlocking {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val repo = repository {
            if (requests.get() == 1) {
                entered.countDown()
                assertTrue(release.await(5, TimeUnit.SECONDS))
            }
            response(it)
        }
        repo.setEnabled(true)
        val lookup = async(Dispatchers.Default) { repo.lookup("ABC123") }
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        repo.setEnabled(false)
        release.countDown()
        assertEquals(AircraftLookup.Disabled, withTimeout(5000) { lookup.await() })
        repo.setEnabled(true)
        assertTrue(repo.lookup("ABC123") is AircraftLookup.Found)
        assertEquals(2, requests.get())
    }

    @Test
    fun cancellingASelectionReleasesTheQueueForTheNextAircraft() = runBlocking {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val repo = repository {
            if (requests.get() == 1) {
                entered.countDown()
                release.await(5, TimeUnit.SECONDS)
            }
            response(it)
        }
        repo.setEnabled(true)
        val old = async(Dispatchers.Default) { repo.lookup("ABC123") }
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        withTimeout(5000) { old.cancelAndJoin() }
        release.countDown()
        assertTrue(repo.lookup("DEF456") is AircraftLookup.Found)
        assertEquals(2, requests.get())
    }

    @Test
    fun explicitRetryRefreshesAnErrorWithoutAnAutomaticRetryLoop() = runBlocking {
        val repo = repository { response(it, if (requests.get() == 1) 500 else 200) }
        repo.setEnabled(true)
        repo.lookup("ABC123")
        repo.lookup("ABC123")
        assertEquals(1, requests.get())
        assertTrue(repo.lookup("ABC123", refresh = true) is AircraftLookup.Found)
        assertEquals(2, requests.get())
    }

    @Test
    fun oversizedSuccessBodyIsRejected() = runBlocking {
        val repo = repository { response(it, text = "x".repeat(65537)) }
        repo.setEnabled(true)
        assertTrue(repo.lookup("ABC123") is AircraftLookup.Unavailable)
    }

    @Test
    fun noCreditedPhotoMeansNoImageDownloadAndNegativePhotoCache() = runBlocking {
        val repo = repository { response(it, text = """{"status":200,"data":[]}""") }
        repo.setEnabled(true)
        val info = AircraftOnlineInfo("ABC123", "G-TEST", null, null, null, null, null)
        assertNull(repo.photo(info))
        assertNull(repo.photo(info))
        assertEquals(1, requests.get())
    }

    @Test
    fun loadsOnlyABoundedCreditedThumbnailAndKeepsItInMemory() = runBlocking {
        val bytes =
            ByteArrayOutputStream()
                .also {
                    Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
                        .compress(Bitmap.CompressFormat.PNG, 100, it)
                }
                .toByteArray()
        val repo = repository {
            if (it.url.encodedPath.startsWith("/api/")) {
                assertEquals("ABC123", it.url.queryParameter("m"))
                assertEquals("G-TEST", it.url.queryParameter("r"))
                response(
                    it,
                    text =
                        """{"status":200,"data":[{"image":"https://airport-data.com/images/aircraft/thumbnails/1.png","link":"https://airport-data.com/aircraft/photo/1","photographer":"Test Photographer"}]}""",
                )
            } else response(it).newBuilder().body(bytes.toResponseBody()).build()
        }
        repo.setEnabled(true)
        val info = AircraftOnlineInfo("ABC123", "G-TEST", null, null, null, null, null)
        val photo = repo.photo(info)!!
        assertEquals(2, photo.bitmap.width)
        assertEquals("Test Photographer", photo.link.photographer)
        assertSame(photo, repo.photo(info))
        assertEquals(2, requests.get())
    }

    @Test
    fun settingsPersistAndBackupWhitelistsTheBooleanOnly() {
        val repo = repository()
        repo.setEnabled(true)
        assertTrue(repository().settings.value.enabled)
        val backup =
            ConfigurationBackup(
                emptyList(),
                emptyList(),
                emptyList(),
                mapOf(AircraftOnlineRepository.ENABLED_KEY to true),
                true,
            )
        assertEquals(
            true,
            BackupFormat.decode(BackupFormat.encode(backup))
                .radio[AircraftOnlineRepository.ENABLED_KEY],
        )
    }

    @Test
    fun restoringDisabledPreferenceStopsNetworkAndClosingIsFinal() = runBlocking {
        val repo = repository()
        repo.setEnabled(true)
        app.getSharedPreferences("radio", 0)
            .edit()
            .putBoolean(AircraftOnlineRepository.ENABLED_KEY, false)
            .commit()
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(repo.settings.value.enabled)
        assertEquals(AircraftLookup.Disabled, repo.lookup("ABC123"))
        repo.close()
        repo.setEnabled(true)
        assertEquals(AircraftLookup.Disabled, repo.lookup("ABC123"))
        assertEquals(0, requests.get())
    }

    @Test
    fun disablingDuringPhotoDownloadDiscardsTheBitmap() = runBlocking {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val repo = repository {
            if (it.url.encodedPath.startsWith("/api/"))
                response(
                    it,
                    text =
                        """{"status":200,"data":[{"image":"https://airport-data.com/images/aircraft/thumbnails/1.png","link":"https://airport-data.com/aircraft/photo/1","photographer":"Photographer"}]}""",
                )
            else {
                entered.countDown()
                release.await(5, TimeUnit.SECONDS)
                response(it, text = "not an image")
            }
        }
        repo.setEnabled(true)
        val job =
            async(Dispatchers.Default) {
                repo.photo(AircraftOnlineInfo("ABC123", null, null, null, null, null, null))
            }
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        repo.setEnabled(false)
        release.countDown()
        assertNull(withTimeout(5000) { job.await() })
        assertEquals(2, requests.get())
    }

    @Test
    fun oversizedPhotoIsRejectedBeforeBitmapDecode() = runBlocking {
        val repo = repository {
            if (it.url.encodedPath.startsWith("/api/"))
                response(
                    it,
                    text =
                        """{"status":200,"data":[{"image":"https://airport-data.com/images/aircraft/thumbnails/1.png","link":"https://airport-data.com/aircraft/photo/1","photographer":"Photographer"}]}""",
                )
            else response(it, text = "x".repeat(1_000_001))
        }
        repo.setEnabled(true)
        assertNull(repo.photo(AircraftOnlineInfo("ABC123", null, null, null, null, null, null)))
        assertEquals(2, requests.get())
    }

    @Test
    fun malformedPhotoAndInvalidIdentityCannotTriggerOffsiteDownloads() = runBlocking {
        val repo = repository {
            response(
                it,
                text =
                    """{"status":200,"data":[{"image":"https://evil.example/1.png","link":"https://airport-data.com/aircraft/photo/1","photographer":"Photographer"}]}""",
            )
        }
        repo.setEnabled(true)
        assertNull(repo.photo(AircraftOnlineInfo("../abc", null, null, null, null, null, null)))
        assertEquals(0, requests.get())
        assertNull(repo.photo(AircraftOnlineInfo("ABC123", null, null, null, null, null, null)))
        assertEquals(1, requests.get())
    }
}
