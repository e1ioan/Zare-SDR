package dev.carpathian.sdr

import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class OfflineMapPolicyTest {
    @After
    fun cleanup() {
        MapNetworking.end()
        MapNetworking.offlineOnly = false
    }

    @Test
    fun tileBoundsAreConservativeAndGrowWithDetail() {
        val world = OfflineMapArea(85.05112878, 180.0, -85.05112878, -180.0)
        assertEquals(2, world.tileEstimate(0).toInt())
        assertEquals(2730, world.tileEstimate(5).toInt())
        assertTrue(world.tileEstimate(6) > OFFLINE_TILE_LIMIT)
        val porto = OfflineMapArea(41.2, -8.5, 41.1, -8.7)
        var last = 0L
        for (zoom in 0..14) {
            val count = porto.tileEstimate(zoom)
            assertTrue(count >= last)
            last = count
        }
        assertTrue(porto.tileEstimate(10) < OFFLINE_TILE_LIMIT)
        for (bad in
            listOf(
                doubleArrayOf(Double.NaN, 10.0, 0.0, -10.0),
                doubleArrayOf(90.0, 10.0, 0.0, -10.0),
                doubleArrayOf(50.0, -170.0, 40.0, 170.0),
            )) {
            assertThrows(IllegalArgumentException::class.java) {
                OfflineMapArea(bad[0], bad[1], bad[2], bad[3])
            }
        }
    }

    @Test
    fun concurrentAttemptsCannotExceedTileBudgetAndBytesFailClosed() {
        val budget = OfflineMapBudget(30, 10)
        val admitted = AtomicInteger()
        val threads =
            List(4) {
                Thread {
                    repeat(20) {
                        try {
                            budget.request(true)
                            admitted.incrementAndGet()
                        } catch (_: IOException) {}
                    }
                }
            }
        threads.forEach { it.start() }
        threads.forEach { it.join() }
        assertEquals(30, admitted.get())
        budget.request(false) // Glyphs/styles count against bytes but not tiles.
        budget.received(7)
        assertEquals(3L, budget.allowance())
        assertThrows(IOException::class.java) { budget.received(4) }
        assertEquals(7L, budget.bytes)
        budget.received(3)
        budget.close()
        assertThrows(IOException::class.java) { budget.request(false) }
        assertThrows(IOException::class.java) { budget.allowance() }
    }

    @Test
    fun offlineNetworkGateAndDownloadIdentificationApplyToRealClient() {
        val requests = AtomicInteger()
        val client =
            MapNetworking.client
                .newBuilder()
                .addInterceptor { chain ->
                    assertTrue(chain.request().header("User-Agent")!!.startsWith("Zare/"))
                    requests.incrementAndGet()
                    Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(byteArrayOf(1, 2, 3).toResponseBody())
                        .build()
                }
                .build()
        val request = Request.Builder().url("https://tiles.openfreemap.org/test/1/1/1.pbf").build()
        MapNetworking.offlineOnly = true
        assertThrows(IOException::class.java) { client.newCall(request).execute() }
        assertEquals(0, requests.get())
        MapNetworking.begin { fail(it) }
        client.newCall(request).execute().use {
            assertArrayEquals(byteArrayOf(1, 2, 3), it.body!!.bytes())
        }
        assertEquals(1, requests.get())
        MapNetworking.end()
        assertThrows(IOException::class.java) { client.newCall(request).execute() }
        assertEquals(4, MapNetworking.client.dispatcher.maxRequests)
        assertEquals(4, MapNetworking.client.dispatcher.maxRequestsPerHost)
    }

    @Test
    fun oversizedResourceClosesDownloadAndReportsOnlyOnce() {
        val failed = AtomicInteger()
        val requests = AtomicInteger()
        val client =
            MapNetworking.client
                .newBuilder()
                .addInterceptor { chain ->
                    requests.incrementAndGet()
                    Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(ByteArray(8_000_001).toResponseBody())
                        .build()
                }
                .build()
        MapNetworking.begin { failed.incrementAndGet() }
        val request = Request.Builder().url("https://tiles.openfreemap.org/1/0/0.pbf").build()
        repeat(2) { assertThrows(IOException::class.java) { client.newCall(request).execute() } }
        assertEquals(1, requests.get())
        assertEquals(1, failed.get())
    }

    @Test
    fun cancelledOldResponseCannotConsumeOrFailANewerDownload() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val failed = AtomicInteger()
        val client =
            MapNetworking.client
                .newBuilder()
                .addInterceptor { chain ->
                    entered.countDown()
                    check(release.await(3, TimeUnit.SECONDS))
                    Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(byteArrayOf(1).toResponseBody())
                        .build()
                }
                .build()
        MapNetworking.begin { failed.incrementAndGet() }
        val errors = AtomicInteger()
        val thread = Thread {
            try {
                client
                    .newCall(
                        Request.Builder().url("https://tiles.openfreemap.org/1/0/0.pbf").build()
                    )
                    .execute()
                    .close()
            } catch (_: IOException) {
                errors.incrementAndGet()
            }
        }
        thread.start()
        assertTrue(entered.await(3, TimeUnit.SECONDS))
        MapNetworking.end()
        MapNetworking.begin { failed.incrementAndGet() }
        release.countDown()
        thread.join(5000)
        assertFalse(thread.isAlive)
        assertEquals(1, errors.get())
        assertEquals(0, failed.get())
    }
}
