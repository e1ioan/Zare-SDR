package dev.carpathian.sdr

import android.content.ComponentCallbacks
import android.content.res.Configuration
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.carpathian.sdr.core.foxhunt.*
import org.json.JSONArray
import org.json.JSONObject
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.geometry.LatLngBounds
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Style
import org.maplibre.android.style.expressions.Expression.*
import org.maplibre.android.style.layers.CircleLayer
import org.maplibre.android.style.layers.FillLayer
import org.maplibre.android.style.layers.LineLayer
import org.maplibre.android.style.layers.PropertyFactory.*
import org.maplibre.android.style.sources.GeoJsonSource

private fun JSONArray.lngLat(p: GeoPoint) = put(JSONArray().put(p.longitude).put(p.latitude))

private fun feature(geometry: JSONObject, properties: JSONObject = JSONObject()) =
    JSONObject().put("type", "Feature").put("properties", properties).put("geometry", geometry)

private fun collection(features: List<JSONObject>) =
    JSONObject().put("type", "FeatureCollection").put("features", JSONArray(features)).toString()

/** Forward rays only: from each placed true-north mark along its bearing. */
internal fun foxRaysGeoJson(hunt: FoxHunt?, fix: FixResult?): String {
    val rejected =
        when (fix) {
            is FixResult.Estimate -> fix.rejected
            is FixResult.Problem -> fix.rejected
            null -> emptyList()
        }.toSet()
    val estimate = fix as? FixResult.Estimate
    val features =
        hunt?.marks.orEmpty().mapNotNull { m ->
            val p = m.position ?: return@mapNotNull null
            if (!m.trueNorth) return@mapNotNull null
            val reach =
                estimate?.let { (bearingAndDistance(p, it.position).second * 1.6).coerceIn(500.0, 40_000.0) }
                    ?: 15_000.0
            feature(
                JSONObject()
                    .put("type", "LineString")
                    .put("coordinates", JSONArray().lngLat(p).lngLat(travel(p, m.bearingDeg, reach))),
                JSONObject().put("rejected", m.id in rejected),
            )
        }
    return collection(features)
}

internal fun foxPointsGeoJson(hunt: FoxHunt?, phone: FoxFixSample?): String {
    val features =
        hunt?.marks.orEmpty().mapNotNull { m ->
            val p = m.position ?: return@mapNotNull null
            feature(
                JSONObject().put("type", "Point").put("coordinates", JSONArray().put(p.longitude).put(p.latitude)),
                JSONObject().put("kind", if (m.manualPosition) "manual" else "mark"),
            )
        } +
            listOfNotNull(
                phone?.let {
                    feature(
                        JSONObject()
                            .put("type", "Point")
                            .put("coordinates", JSONArray().put(it.position.longitude).put(it.position.latitude)),
                        JSONObject().put("kind", "phone"),
                    )
                }
            )
    return collection(features)
}

internal fun foxAreaGeoJson(fix: FixResult?): String {
    val e = fix as? FixResult.Estimate ?: return collection(emptyList())
    val ring = JSONArray()
    e.outline.forEach { ring.lngLat(it) }
    e.outline.firstOrNull()?.let { ring.lngLat(it) }
    return collection(
        listOf(
            feature(JSONObject().put("type", "Polygon").put("coordinates", JSONArray().put(ring))),
            feature(
                JSONObject()
                    .put("type", "Point")
                    .put("coordinates", JSONArray().put(e.position.longitude).put(e.position.latitude)),
                JSONObject().put("kind", "estimate"),
            ),
        )
    )
}

/**
 * MAP view of one hunt. Rays, the uncertainty area and points are GeoJSON layers on the shared
 * MapLibre/offline basemap. With [placing] set, one tap places that mark's observation point.
 */
@Composable
internal fun FoxHuntMap(
    hunt: FoxHunt?,
    fix: FixResult?,
    phone: FoxFixSample?,
    placing: Boolean,
    onPlace: (GeoPoint) -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val offlineMaps = remember { OfflineMaps.get(context) }
    val mode by offlineMaps.mode.collectAsState()
    val downloads by offlineMaps.state.collectAsState()
    var fallback by remember { mutableStateOf(false) }
    var mapError by remember { mutableStateOf<String?>(null) }
    var map by remember { mutableStateOf<MapLibreMap?>(null) }
    var loaded by remember { mutableIntStateOf(0) }
    var styleRevision by remember { mutableIntStateOf(0) }
    var framed by remember { mutableStateOf(false) }
    val place by rememberUpdatedState(onPlace)
    val placingNow by rememberUpdatedState(placing)
    val rays = remember(hunt, fix) { foxRaysGeoJson(hunt, fix) }
    val points = remember(hunt, phone) { foxPointsGeoJson(hunt, phone) }
    val area = remember(fix) { foxAreaGeoJson(fix) }
    val latest by rememberUpdatedState(Triple(rays, points, area))
    val mapView = remember {
        ReceivedMaps.initialize(context)
        MapView(context).apply { onCreate(null) }
    }
    var disposed by remember { mutableStateOf(false) }
    DisposableEffect(mapView, owner) {
        var started = false
        var resumed = false
        fun start() {
            if (!started) {
                mapView.onStart()
                started = true
            }
        }
        fun resume() {
            start()
            if (!resumed) {
                mapView.onResume()
                resumed = true
            }
        }
        fun pause() {
            if (resumed) {
                mapView.onPause()
                resumed = false
            }
        }
        fun stop() {
            pause()
            if (started) {
                mapView.onStop()
                started = false
            }
        }
        if (owner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) start()
        if (owner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) resume()
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> start()
                Lifecycle.Event.ON_RESUME -> resume()
                Lifecycle.Event.ON_PAUSE -> pause()
                Lifecycle.Event.ON_STOP -> stop()
                else -> Unit
            }
        }
        owner.lifecycle.addObserver(observer)
        val memory =
            object : ComponentCallbacks {
                override fun onConfigurationChanged(config: Configuration) {}

                override fun onLowMemory() {
                    mapView.onLowMemory()
                }
            }
        context.applicationContext.registerComponentCallbacks(memory)
        mapView.addOnDidFailLoadingMapListener { message ->
            if (!disposed) {
                mapError = "Basemap unavailable: ${message.take(120)}"
                fallback = true
            }
        }
        mapView.getMapAsync { ready ->
            if (!disposed) {
                map = ready
                ready.moveCamera(CameraUpdateFactory.newLatLngZoom(LatLng(0.0, 0.0), 1.0))
                ready.addOnMapClickListener { latLng ->
                    if (placingNow) {
                        place(GeoPoint(latLng.latitude, latLng.longitude))
                        true
                    } else false
                }
            }
        }
        onDispose {
            disposed = true
            owner.lifecycle.removeObserver(observer)
            context.applicationContext.unregisterComponentCallbacks(memory)
            stop()
            mapView.onDestroy()
            map = null
        }
    }
    LaunchedEffect(mode, downloads.generation) {
        fallback = false
        mapError = null
    }
    LaunchedEffect(map, mode, downloads.generation, fallback) {
        val ready = map ?: return@LaunchedEffect
        loaded = 0
        val revision = ++styleRevision
        val style =
            if (mode != BasemapMode.NONE && !fallback) Style.Builder().fromUri(BASEMAP_STYLE)
            else Style.Builder().fromJson(EMPTY_STYLE)
        ready.setStyle(style) { s ->
            if (!disposed && styleRevision == revision) {
                val (r, p, a) = latest
                s.addSource(GeoJsonSource("fox-area", a))
                s.addLayer(
                    FillLayer("fox-area-fill", "fox-area")
                        .withFilter(eq(geometryType(), literal("Polygon")))
                        .withProperties(fillColor("#ffc857"), fillOpacity(.18f))
                )
                s.addLayer(
                    LineLayer("fox-area-line", "fox-area")
                        .withFilter(eq(geometryType(), literal("Polygon")))
                        .withProperties(lineColor("#ffc857"), lineWidth(2f), lineDasharray(arrayOf(2f, 2f)))
                )
                s.addSource(GeoJsonSource("fox-rays", r))
                s.addLayer(
                    LineLayer("fox-rays-used", "fox-rays")
                        .withFilter(eq(get("rejected"), literal(false)))
                        .withProperties(lineColor("#4dd3e4"), lineWidth(3f), lineOpacity(.9f))
                )
                s.addLayer(
                    LineLayer("fox-rays-rejected", "fox-rays")
                        .withFilter(eq(get("rejected"), literal(true)))
                        .withProperties(lineColor("#9aafbf"), lineWidth(2f), lineDasharray(arrayOf(1f, 2f)))
                )
                s.addLayer(
                    CircleLayer("fox-estimate", "fox-area")
                        .withFilter(eq(geometryType(), literal("Point")))
                        .withProperties(
                            circleRadius(9f),
                            circleOpacity(0f),
                            circleStrokeColor("#ffc857"),
                            circleStrokeWidth(3f),
                        )
                )
                s.addSource(GeoJsonSource("fox-points", p))
                s.addLayer(
                    CircleLayer("fox-points", "fox-points")
                        .withProperties(
                            circleRadius(match(get("kind"), literal(6f), stop("phone", 7f))),
                            circleColor(match(get("kind"), literal("#4dd3e4"), stop("phone", "#ffffff"), stop("manual", "#13232f"))),
                            circleStrokeColor(match(get("kind"), literal("#13232f"), stop("manual", "#4dd3e4"), stop("phone", "#1a73e8"))),
                            circleStrokeWidth(2.5f),
                        )
                )
                loaded++
            }
        }
    }
    LaunchedEffect(rays, points, area, loaded) {
        if (loaded > 0)
            map?.style?.let { style ->
                style.getSourceAs<GeoJsonSource>("fox-rays")?.setGeoJson(rays)
                style.getSourceAs<GeoJsonSource>("fox-points")?.setGeoJson(points)
                style.getSourceAs<GeoJsonSource>("fox-area")?.setGeoJson(area)
            }
    }
    fun frame() {
        val ready = map ?: return
        val positions =
            hunt?.marks.orEmpty().mapNotNull { it.position } +
                listOfNotNull(phone?.position, (fix as? FixResult.Estimate)?.position) +
                (fix as? FixResult.Estimate)?.outline.orEmpty()
        if (positions.size == 1)
            ready.animateCamera(CameraUpdateFactory.newLatLngZoom(LatLng(positions[0].latitude, positions[0].longitude), 14.0))
        else if (positions.size > 1)
            ready.animateCamera(
                CameraUpdateFactory.newLatLngBounds(
                    LatLngBounds.Builder().includes(positions.map { LatLng(it.latitude, it.longitude) }).build(),
                    60,
                )
            )
    }
    LaunchedEffect(map, loaded) {
        if (map != null && loaded > 0 && !framed) {
            framed = true
            frame()
        }
    }
    Column(modifier) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            MapOptions(map)
            Spacer(Modifier.weight(1f))
            TextButton(onClick = ::frame) { Text("Fit") }
        }
        if (placing)
            Text(
                "Tap the map where you stood for this mark",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.primary,
            )
        if (mode == BasemapMode.OFFLINE) Text("Offline basemap · downloaded areas only", fontSize = 11.sp)
        mapError?.let { Text(it, fontSize = 11.sp) }
        AndroidView(factory = { mapView }, modifier = Modifier.fillMaxWidth().weight(1f).heightIn(min = 120.dp))
        Text(
            "Solid lines: bearings used · dotted: set aside · shaded: likely area",
            fontSize = 11.sp,
        )
        Text("MapLibre · OpenFreeMap · © OpenMapTiles · © OpenStreetMap contributors", fontSize = 10.sp)
    }
}
