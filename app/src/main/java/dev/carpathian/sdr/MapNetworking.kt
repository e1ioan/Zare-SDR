package dev.carpathian.sdr

import java.io.IOException
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer

internal object MapNetworking {
    @Volatile var offlineOnly = false
    @Volatile private var budget: OfflineMapBudget? = null
    @Volatile private var failed: ((String) -> Unit)? = null
    // Serial downloads also bound buffering and prevent four in-flight bodies overshooting the cap.
    private val gate = Semaphore(1, true)

    fun begin(onFailure: (String) -> Unit) {
        check(budget == null)
        failed = onFailure
        budget = OfflineMapBudget()
    }

    fun end() {
        budget?.close()
        budget = null
        failed = null
    }

    val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .dispatcher(
                Dispatcher().apply {
                    maxRequests = 4
                    maxRequestsPerHost = 4
                }
            )
            .callTimeout(45, TimeUnit.SECONDS)
            .addInterceptor { chain ->
                val download = budget
                if (offlineOnly && download == null) throw IOException("Offline map mode")
                val request =
                    chain
                        .request()
                        .newBuilder()
                        .header(
                            "User-Agent",
                            "Zare/${BuildConfig.VERSION_NAME} (Android; https://github.com/e1ioan/Zare-SDR)",
                        )
                        .build()
                if (download == null) return@addInterceptor chain.proceed(request)
                try {
                    gate.acquire()
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw IOException("Map request cancelled", e)
                }
                try {
                    // Glyph PBFs are resources, not geographic tiles. Count geographic tile
                    // attempts.
                    val tile =
                        Regex("/\\d+/\\d+/\\d+(?:\\.[a-z0-9]+)?$")
                            .containsMatchIn(request.url.encodedPath)
                    download.request(tile)
                    val response = chain.proceed(request)
                    response.use {
                        val body = response.body ?: return@addInterceptor response
                        val buffer = Buffer()
                        body.source().use { source ->
                            while (true) {
                                val allowance = download.allowance()
                                if (allowance <= 0)
                                    throw OfflineMapLimit("Download reached the 50 MB limit")
                                if (buffer.size >= 8_000_000)
                                    throw OfflineMapLimit("Map resource too large")
                                val read =
                                    source.read(
                                        buffer,
                                        minOf(8192, allowance, 8_000_000 - buffer.size),
                                    )
                                if (read < 0) break
                                download.received(read)
                            }
                        }
                        return@addInterceptor response
                            .newBuilder()
                            .body(buffer.readByteArray().toResponseBody(body.contentType()))
                            .build()
                    }
                } catch (e: Exception) {
                    if (e is OfflineMapLimit && budget === download && !download.closed) {
                        download.close()
                        failed?.invoke(e.message?.take(160) ?: "Map download failed")
                    }
                    if (e is InterruptedException) Thread.currentThread().interrupt()
                    throw IOException(e.message ?: "Map download failed", e)
                } finally {
                    gate.release()
                }
            }
            .build()
    }
}
