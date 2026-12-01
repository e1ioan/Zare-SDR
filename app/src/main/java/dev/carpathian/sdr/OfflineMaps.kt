package dev.carpathian.sdr

import android.content.Context
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import org.maplibre.android.MapLibre
import org.maplibre.android.geometry.LatLngBounds
import org.maplibre.android.offline.*

internal data class SavedMapArea(
    val id: Long,
    val name: String,
    val area: OfflineMapArea,
    val zoom: Int,
    val tiles: Long = 0,
    val bytes: Long = 0,
    val complete: Boolean = false,
)

internal data class OfflineMapsState(
    val regions: List<SavedMapArea> = emptyList(),
    val loading: Boolean = true,
    val active: Long? = null,
    val creating: Boolean = false,
    val message: String = "",
    val generation: Long = 0,
)

/** App-owned map storage; no Activity, radio, location permission or background autorun. */
internal class OfflineMaps private constructor(context: Context) {
    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences("radio", 0)
    private val handler = Handler(Looper.getMainLooper())
    private val mutableMode =
        MutableStateFlow(
            BasemapMode.entries.getOrElse(prefs.getInt(MAP_MODE_KEY, 0)) { BasemapMode.ONLINE }
        )
    val mode = mutableMode.asStateFlow()
    private val mutable = MutableStateFlow(OfflineMapsState())
    val state = mutable.asStateFlow()
    private val manager: OfflineManager
    private val regions = mutableMapOf<Long, OfflineRegion>()
    private var ticket = 0L
    private var listing = false
    private val deleting = mutableSetOf<Long>()

    init {
        ReceivedMaps.initialize(app)
        manager = OfflineManager.getInstance(app)
        connectivity()
        refresh()
    }

    private fun connectivity() {
        val download = mutable.value.creating || mutable.value.active != null
        MapNetworking.offlineOnly = mode.value != BasemapMode.ONLINE && !download
        MapLibre.setConnected(if (MapNetworking.offlineOnly) false else null)
    }

    fun setMode(value: BasemapMode) {
        mutableMode.value = value
        prefs.edit().putInt(MAP_MODE_KEY, value.ordinal).apply()
        mutable.value = mutable.value.copy(generation = mutable.value.generation + 1)
        connectivity()
    }

    private fun reloadMode() {
        val value =
            BasemapMode.entries.getOrElse(prefs.getInt(MAP_MODE_KEY, 0)) { BasemapMode.ONLINE }
        if (mutableMode.value != value) {
            mutableMode.value = value
            connectivity()
        }
    }

    fun refresh() {
        reloadMode()
        if (mutable.value.active != null || mutable.value.creating || listing) return
        listing = true
        mutable.value = mutable.value.copy(loading = true)
        manager.listOfflineRegions(
            object : OfflineManager.ListOfflineRegionsCallback {
                override fun onList(offlineRegions: Array<OfflineRegion>?) {
                    listing = false
                    regions.clear()
                    val saved =
                        offlineRegions.orEmpty().mapNotNull { region ->
                            try {
                                val data = JSONObject(String(region.metadata, Charsets.UTF_8))
                                if (data.optString("owner") != "Zare") return@mapNotNull null
                                val definition =
                                    region.definition as? OfflineTilePyramidRegionDefinition
                                        ?: return@mapNotNull null
                                val b = definition.bounds ?: return@mapNotNull null
                                val item =
                                    SavedMapArea(
                                        region.id,
                                        data.getString("name"),
                                        OfflineMapArea(
                                            b.latitudeNorth,
                                            b.longitudeEast,
                                            b.latitudeSouth,
                                            b.longitudeWest,
                                        ),
                                        definition.maxZoom.toInt(),
                                    )
                                region.setDownloadState(OfflineRegion.STATE_INACTIVE)
                                regions[region.id] = region
                                item
                            } catch (_: Exception) {
                                null
                            }
                        }
                    mutable.value = mutable.value.copy(regions = saved, loading = false)
                    regions.values.forEach { region ->
                        region.getStatus(
                            object : OfflineRegion.OfflineRegionStatusCallback {
                                override fun onStatus(status: OfflineRegionStatus?) {
                                    status?.let { update(region.id, it) }
                                }

                                override fun onError(error: String?) {
                                    message(error ?: "Cannot read saved map status")
                                }
                            }
                        )
                    }
                }

                override fun onError(error: String) {
                    listing = false
                    mutable.value = mutable.value.copy(loading = false, message = error.take(160))
                }
            }
        )
    }

    private fun message(text: String) {
        mutable.value = mutable.value.copy(message = text.take(180))
    }

    private fun update(id: Long, status: OfflineRegionStatus) {
        mutable.value =
            mutable.value.copy(
                regions =
                    mutable.value.regions.map {
                        if (it.id == id)
                            it.copy(
                                tiles = status.completedTileCount,
                                bytes = status.completedResourceSize,
                                complete = status.isComplete,
                            )
                        else it
                    }
            )
    }

    fun download(name: String, area: OfflineMapArea, zoom: Int) {
        if (mutable.value.creating || mutable.value.active != null || mutable.value.loading) return
        require(name.isNotBlank() && name.length <= 80)
        require(area.tileEstimate(zoom) <= OFFLINE_TILE_LIMIT) {
            "Reduce area or detail to stay below 3,000 tiles"
        }
        val request = ++ticket
        mutable.value = mutable.value.copy(creating = true, message = "Preparing download…")
        MapNetworking.begin { reason -> handler.post { if (ticket == request) finish(reason) } }
        connectivity()
        val definition =
            OfflineTilePyramidRegionDefinition(
                BASEMAP_STYLE,
                LatLngBounds.from(area.north, area.east, area.south, area.west),
                0.0,
                zoom.toDouble(),
                1f,
                true,
            )
        val metadata =
            JSONObject().put("owner", "Zare").put("name", name.trim()).toString().toByteArray()
        manager.createOfflineRegion(
            definition,
            metadata,
            object : OfflineManager.CreateOfflineRegionCallback {
                override fun onCreate(region: OfflineRegion) {
                    if (ticket != request) {
                        region.delete(
                            object : OfflineRegion.OfflineRegionDeleteCallback {
                                override fun onDelete() {}

                                override fun onError(error: String) {
                                    message(error)
                                }
                            }
                        )
                        return
                    }
                    regions[region.id] = region
                    mutable.value =
                        mutable.value.copy(
                            creating = false,
                            active = region.id,
                            regions =
                                mutable.value.regions +
                                    SavedMapArea(region.id, name.trim(), area, zoom),
                            message = "Downloading tiles, labels and icons…",
                        )
                    region.setObserver(
                        object : OfflineRegion.OfflineRegionObserver {
                            override fun onStatusChanged(status: OfflineRegionStatus) {
                                if (ticket != request || mutable.value.active != region.id) return
                                update(region.id, status)
                                when {
                                    status.completedTileCount > OFFLINE_TILE_LIMIT ||
                                        status.completedResourceSize > OFFLINE_BYTE_LIMIT ->
                                        finish("Area exceeds download limits; choose less detail")
                                    status.isComplete ->
                                        finish("${name.trim()} is available offline")
                                }
                            }

                            override fun onError(error: OfflineRegionError) {
                                if (ticket == request)
                                    finish("Download interrupted: ${error.message}")
                            }

                            override fun mapboxTileCountLimitExceeded(limit: Long) {
                                if (ticket == request) finish("Tile limit reached")
                            }
                        }
                    )
                    region.setDownloadState(OfflineRegion.STATE_ACTIVE)
                }

                override fun onError(error: String) {
                    if (ticket == request) finish(error)
                }
            },
        )
    }

    private fun finish(text: String) {
        val id = mutable.value.active
        ++ticket // Retire status/error/create callbacks before stopping native work.
        id?.let { regions[it]?.setDownloadState(OfflineRegion.STATE_INACTIVE) }
        MapNetworking.end()
        MapNetworking.client.dispatcher.cancelAll()
        mutable.value =
            mutable.value.copy(
                active = null,
                creating = false,
                message = text.take(180),
                generation = mutable.value.generation + 1,
            )
        connectivity()
    }

    fun cancel() {
        if (mutable.value.creating || mutable.value.active != null)
            finish("Download cancelled; incomplete area can be deleted")
    }

    fun delete(id: Long) {
        if (mutable.value.active == id) cancel()
        val region = regions[id] ?: return
        if (!deleting.add(id)) return
        region.delete(
            object : OfflineRegion.OfflineRegionDeleteCallback {
                override fun onDelete() {
                    deleting.remove(id)
                    regions.remove(id)
                    mutable.value =
                        mutable.value.copy(
                            regions = mutable.value.regions.filterNot { it.id == id },
                            message = "Area deleted",
                            generation = mutable.value.generation + 1,
                        )
                }

                override fun onError(error: String) {
                    deleting.remove(id)
                    message(error)
                }
            }
        )
    }

    companion object {
        private var instance: OfflineMaps? = null

        fun get(context: Context): OfflineMaps =
            (instance ?: OfflineMaps(context).also { instance = it }).also { it.reloadMode() }
    }
}
