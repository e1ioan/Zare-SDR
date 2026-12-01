package dev.carpathian.sdr

import java.io.IOException
import kotlin.math.*

internal const val BASEMAP_STYLE = "https://tiles.openfreemap.org/styles/liberty"
internal const val MAP_MODE_KEY = "mapBasemapModeV1"
internal const val OFFLINE_TILE_LIMIT = 3000L
internal const val OFFLINE_BYTE_LIMIT = 50_000_000L

internal enum class BasemapMode(val label: String) {
    ONLINE("Online"),
    OFFLINE("Offline"),
    NONE("No basemap"),
}

internal data class OfflineMapArea(
    val north: Double,
    val east: Double,
    val south: Double,
    val west: Double,
) {
    init {
        require(listOf(north, east, south, west).all { it.isFinite() })
        require(south >= -85.05112878 && north <= 85.05112878 && south < north)
        require(west >= -180 && east <= 180 && west < east) {
            "Choose an area on one side of the date line"
        }
    }

    /** Conservative upper bound, including tile boundaries and two possible style sources. */
    fun tileEstimate(maxZoom: Int): Long {
        require(maxZoom in 0..14)
        var total = 0L
        for (zoom in 0..maxZoom) {
            val n = 1L shl zoom
            fun x(lon: Double) = floor((lon + 180) / 360 * n).toLong().coerceIn(0, n - 1)
            fun y(lat: Double): Long {
                val rad = Math.toRadians(lat)
                return floor((1 - ln(tan(rad) + 1 / cos(rad)) / PI) / 2 * n)
                    .toLong()
                    .coerceIn(0, n - 1)
            }
            total += (x(east) - x(west) + 1) * (y(south) - y(north) + 1) * 2
        }
        return total
    }
}

/**
 * Per explicit download; shared cache hits cost no network budget. Attempts/retries still count.
 */
internal class OfflineMapLimit(message: String) : IOException(message)

internal class OfflineMapBudget(
    private val tileLimit: Long = OFFLINE_TILE_LIMIT,
    private val byteLimit: Long = OFFLINE_BYTE_LIMIT,
) {
    var tiles = 0L
        private set

    var bytes = 0L
        private set

    var closed = false
        private set

    @Synchronized
    fun request(isTile: Boolean) {
        checkOpen()
        if (isTile && tiles >= tileLimit)
            throw OfflineMapLimit("Download reached the 3,000 tile limit")
        if (isTile) tiles++
    }

    @Synchronized
    fun allowance(): Long {
        checkOpen()
        return byteLimit - bytes
    }

    @Synchronized
    fun received(count: Long) {
        checkOpen()
        if (count < 0 || count > byteLimit - bytes)
            throw OfflineMapLimit("Download reached the 50 MB limit")
        bytes += count
    }

    @Synchronized
    fun close() {
        closed = true
    }

    private fun checkOpen() {
        if (closed) throw IOException("Map download cancelled")
    }
}
