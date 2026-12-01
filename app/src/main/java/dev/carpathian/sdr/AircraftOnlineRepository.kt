package dev.carpathian.sdr

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

internal data class AircraftOnlineSettings(val enabled: Boolean, val generation: Long = 0)

internal sealed interface AircraftLookup {
    data class Found(val info: AircraftOnlineInfo) : AircraftLookup

    data object NotFound : AircraftLookup

    data object Disabled : AircraftLookup

    data class Unavailable(val message: String = "Online details unavailable") : AircraftLookup
}

internal data class AircraftOnlinePhoto(val link: AircraftPhotoLink, val bitmap: Bitmap)

/** UI-owned requests; no decoder/pool callback calls this object. Caches are memory-only. */
internal class AircraftOnlineRepository(
    context: Context,
    private val client: OkHttpClient =
        OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .callTimeout(8, TimeUnit.SECONDS)
            .build(),
    private val now: () -> Long = { System.nanoTime() / 1_000_000 },
    private val spacingMillis: Long = 1000,
) : AutoCloseable {
    companion object {
        const val ENABLED_KEY = "adsbOnlineAircraftInfoV1"
        @Volatile private var instance: AircraftOnlineRepository? = null

        fun get(context: Context): AircraftOnlineRepository =
            instance
                ?: synchronized(this) {
                    instance
                        ?: AircraftOnlineRepository(context.applicationContext).also {
                            instance = it
                        }
                }
    }

    private val control = Any()
    @Volatile private var closed = false
    private val prefs =
        context.applicationContext.getSharedPreferences("radio", Context.MODE_PRIVATE)
    private val generation = AtomicLong()
    private val mutable =
        MutableStateFlow(AircraftOnlineSettings(prefs.getBoolean(ENABLED_KEY, false)))
    val settings = mutable.asStateFlow()
    private val mutex = Mutex()

    private data class Entry(val value: AircraftLookup, val until: Long, val generation: Long)

    private val cache = LinkedHashMap<String, Entry>(128, .75f, true)

    private data class PhotoEntry(
        val value: AircraftOnlinePhoto?,
        val until: Long,
        val generation: Long,
    )

    private val photos = object : LruCache<String, PhotoEntry>(4) {}
    private var nextRequest = 0L
    private var blockedUntil = 0L
    private val listener =
        SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (!closed && key == ENABLED_KEY) applyEnabled(prefs.getBoolean(ENABLED_KEY, false))
        }

    init {
        prefs.registerOnSharedPreferenceChangeListener(listener)
    }

    private fun applyEnabled(enabled: Boolean) =
        synchronized(control) {
            if (closed || mutable.value.enabled == enabled) return@synchronized
            mutable.value = AircraftOnlineSettings(enabled, generation.incrementAndGet())
            if (!enabled) {
                client.dispatcher.cancelAll()
                photos.evictAll()
            }
        }

    fun setEnabled(enabled: Boolean) {
        applyEnabled(enabled)
        prefs.edit().putBoolean(ENABLED_KEY, enabled).apply()
    }

    private fun current(epoch: Long) =
        !closed && settings.value.enabled && generation.get() == epoch

    private class ProviderPaused : IOException("Provider cooldown")

    private data class Payload(val code: Int, val bytes: ByteArray, val retryAfter: String?)

    private suspend fun http(url: HttpUrl, maxBytes: Int, epoch: Long): Payload {
        check(current(epoch))
        if (now() < blockedUntil) throw ProviderPaused()
        delay((nextRequest - now()).coerceAtLeast(0))
        check(current(epoch))
        nextRequest = now() + spacingMillis
        return suspendCancellableCoroutine<Payload> { continuation ->
                val call =
                    client.newCall(
                        Request.Builder()
                            .url(url)
                            .header(
                                "User-Agent",
                                "Zare/${BuildConfig.VERSION_NAME} aircraft details",
                            )
                            .header(
                                "Accept",
                                if (maxBytes > 65536) "image/*" else "application/json",
                            )
                            .build()
                    )
                continuation.invokeOnCancellation { call.cancel() }
                synchronized(control) {
                    if (!continuation.isActive) {
                        call.cancel()
                        return@synchronized
                    }
                    if (!current(epoch)) {
                        call.cancel()
                        continuation.resumeWithException(IOException("Disabled"))
                        return@synchronized
                    }
                    call.enqueue(
                        object : Callback {
                            override fun onFailure(call: Call, error: IOException) {
                                if (continuation.isActive) continuation.resumeWithException(error)
                            }

                            override fun onResponse(call: Call, response: Response) {
                                try {
                                    val result =
                                        response.use {
                                            val body =
                                                it.body ?: throw IOException("Empty response")
                                            if (it.code == 200 && body.contentLength() > maxBytes)
                                                throw IOException("Response too large")
                                            val bytes =
                                                if (it.code == 200)
                                                    body.byteStream().use { input ->
                                                        input.readBytesBounded(maxBytes)
                                                    }
                                                else ByteArray(0)
                                            Payload(it.code, bytes, it.header("Retry-After"))
                                        }
                                    if (continuation.isActive) continuation.resume(result)
                                } catch (error: Exception) {
                                    if (continuation.isActive)
                                        continuation.resumeWithException(error)
                                }
                            }
                        }
                    )
                }
            }
            .also {
                if (it.code == 429 || it.code == 503) {
                    val seconds =
                        (it.retryAfter?.toLongOrNull()
                                ?: runCatching {
                                        (java.time.ZonedDateTime.parse(
                                                it.retryAfter,
                                                java.time.format.DateTimeFormatter
                                                    .RFC_1123_DATE_TIME,
                                            )
                                            .toInstant()
                                            .toEpochMilli() - System.currentTimeMillis()) / 1000
                                    }
                                    .getOrNull()
                                ?: 60L)
                            .coerceIn(1, 86400)
                    blockedUntil = now() + seconds * 1000
                }
            }
    }

    private fun java.io.InputStream.readBytesBounded(limit: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val block = ByteArray(8192)
        while (true) {
            val n = read(block, 0, minOf(block.size, limit + 1 - out.size()))
            if (n < 0) break
            out.write(block, 0, n)
            if (out.size() > limit) throw IOException("Response too large")
        }
        return out.toByteArray()
    }

    suspend fun lookup(value: String, refresh: Boolean = false): AircraftLookup =
        withContext(Dispatchers.IO) {
            val hex = AircraftOnlineData.icao(value) ?: return@withContext AircraftLookup.NotFound
            val epoch = generation.get()
            mutex.withLock {
                if (!current(epoch)) return@withLock AircraftLookup.Disabled
                if (refresh) photos.remove(hex)
                cache[hex]
                    ?.takeIf { !refresh }
                    ?.takeIf { it.generation == epoch && now() < it.until }
                    ?.let {
                        return@withLock it.value
                    }
                val result =
                    try {
                        val response =
                            http(
                                "https://api.adsbdb.com/v0/aircraft/$hex".toHttpUrl(),
                                65536,
                                epoch,
                            )
                        when (response.code) {
                            200 ->
                                AircraftLookup.Found(
                                    AircraftOnlineData.aircraft(
                                        response.bytes.toString(Charsets.UTF_8),
                                        hex,
                                    )
                                )
                            404 -> AircraftLookup.NotFound
                            429,
                            503 ->
                                AircraftLookup.Unavailable(
                                    "Online lookup paused by provider. Try again later."
                                )
                            else -> AircraftLookup.Unavailable()
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: ProviderPaused) {
                        AircraftLookup.Unavailable(
                            "Online lookup paused by provider. Try again later."
                        )
                    } catch (_: Exception) {
                        AircraftLookup.Unavailable()
                    }
                if (!current(epoch)) return@withLock AircraftLookup.Disabled
                val ttl =
                    when (result) {
                        is AircraftLookup.Found -> 86_400_000L
                        AircraftLookup.NotFound -> 3_600_000L
                        else -> 60_000L
                    }
                cache[hex] = Entry(result, now() + ttl, epoch)
                while (cache.size > 128) cache.remove(cache.keys.first())
                result
            }
        }

    suspend fun photo(info: AircraftOnlineInfo, refresh: Boolean = false): AircraftOnlinePhoto? =
        withContext(Dispatchers.IO) {
            if (AircraftOnlineData.icao(info.icao) != info.icao) return@withContext null
            val epoch = generation.get()
            mutex.withLock {
                if (!current(epoch)) return@withLock null
                photos
                    .get(info.icao)
                    ?.takeIf { !refresh }
                    ?.takeIf { it.generation == epoch && now() < it.until }
                    ?.let {
                        return@withLock it.value
                    }
                val value =
                    try {
                        val url =
                            "https://airport-data.com/api/ac_thumb.json"
                                .toHttpUrl()
                                .newBuilder()
                                .addQueryParameter("m", info.icao)
                                .addQueryParameter("n", "1")
                                .apply { info.registration?.let { addQueryParameter("r", it) } }
                                .build()
                        val response = http(url, 65536, epoch)
                        val link =
                            if (response.code == 200)
                                AircraftOnlineData.photo(response.bytes.toString(Charsets.UTF_8))
                            else null
                        if (link == null) null
                        else {
                            val image = http(link.thumbnail, 1_000_000, epoch)
                            if (image.code != 200) null
                            else {
                                val bounds =
                                    BitmapFactory.Options().apply { inJustDecodeBounds = true }
                                BitmapFactory.decodeByteArray(
                                    image.bytes,
                                    0,
                                    image.bytes.size,
                                    bounds,
                                )
                                require(
                                    bounds.outWidth in 1..4096 &&
                                        bounds.outHeight in 1..4096 &&
                                        bounds.outWidth.toLong() * bounds.outHeight <= 4_000_000
                                )
                                val options = BitmapFactory.Options().apply { inSampleSize = 1 }
                                while (
                                    bounds.outWidth / options.inSampleSize > 800 ||
                                        bounds.outHeight / options.inSampleSize > 600
                                ) options.inSampleSize *= 2
                                BitmapFactory.decodeByteArray(
                                        image.bytes,
                                        0,
                                        image.bytes.size,
                                        options,
                                    )
                                    ?.let { AircraftOnlinePhoto(link, it) }
                            }
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        null
                    }
                if (!current(epoch)) return@withLock null
                photos.put(
                    info.icao,
                    PhotoEntry(value, now() + if (value == null) 60_000L else 1_800_000L, epoch),
                )
                value
            }
        }

    override fun close() {
        synchronized(control) {
            if (closed) return
            closed = true
            mutable.value = AircraftOnlineSettings(false, generation.incrementAndGet())
            client.dispatcher.cancelAll()
            photos.evictAll()
        }
        prefs.unregisterOnSharedPreferenceChangeListener(listener)
    }
}
