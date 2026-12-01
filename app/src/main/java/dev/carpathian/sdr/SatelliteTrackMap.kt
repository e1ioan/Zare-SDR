package dev.carpathian.sdr

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.carpathian.sdr.core.satellite.*
import org.json.JSONArray
import org.json.JSONObject
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.maps.*
import org.maplibre.android.style.expressions.Expression.*
import org.maplibre.android.style.layers.*
import org.maplibre.android.style.layers.PropertyFactory.*
import org.maplibre.android.style.sources.GeoJsonSource

internal fun satelliteTrackGeoJson(
    track: List<LookAngle>,
    current: LookAngle?,
    landmark: Pair<Double, Double>? = null,
): String {
    val features = JSONArray()
    SatelliteOrbit.splitDateline(track)
        .filter { it.size > 1 }
        .forEach { segment ->
            val coordinates = JSONArray()
            segment.forEach {
                coordinates.put(JSONArray().put(it.longitudeDeg).put(it.latitudeDeg))
            }
            features.put(
                JSONObject()
                    .put("type", "Feature")
                    .put("properties", JSONObject())
                    .put(
                        "geometry",
                        JSONObject().put("type", "LineString").put("coordinates", coordinates),
                    )
            )
        }
    fun pointFeature(point: LookAngle, role: String) =
        JSONObject()
            .put("type", "Feature")
            .put("properties", JSONObject().put("role", role))
            .put(
                "geometry",
                JSONObject()
                    .put("type", "Point")
                    .put("coordinates", JSONArray().put(point.longitudeDeg).put(point.latitudeDeg)),
            )
    track.forEach { features.put(pointFeature(it, "trace")) }
    current?.let { features.put(pointFeature(it, "current")) }
    landmark?.let { (lat, lon) ->
        features.put(
            JSONObject()
                .put("type", "Feature")
                .put("properties", JSONObject().put("role", "landmark"))
                .put(
                    "geometry",
                    JSONObject()
                        .put("type", "Point")
                        .put("coordinates", JSONArray().put(lon).put(lat)),
                )
        )
    }
    return JSONObject().put("type", "FeatureCollection").put("features", features).toString()
}

/** Uses the shared basemap and phone marker. Map gestures only browse or select a landmark. */
@Composable
internal fun SatelliteTrackMap(
    track: List<LookAngle>,
    observer: Observer?,
    current: LookAngle?,
    landmark: Pair<Double, Double>? = null,
    searchFocus: LandmarkResult? = null,
    onSearchShown: () -> Unit = {},
    onPick: ((Double, Double) -> Unit)? = null,
) {
    val colors = selectedSignalColors()
    val latestColors by rememberUpdatedState(colors)
    val latestPick by rememberUpdatedState(onPick)
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val offlineMaps = remember { OfflineMaps.get(context) }
    val mode by offlineMaps.mode.collectAsState()
    val downloads by offlineMaps.state.collectAsState()
    var fallback by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    val view = remember {
        ReceivedMaps.initialize(context)
        MapView(context).apply { onCreate(null) }
    }
    var map by remember { mutableStateOf<MapLibreMap?>(null) }
    var disposed by remember { mutableStateOf(false) }
    val json =
        remember(track, current, landmark) { satelliteTrackGeoJson(track, current, landmark) }
    val latest by rememberUpdatedState(json)
    val initialCamera = remember { MapInitialCamera() }
    var phoneStyle by remember { mutableStateOf<Style?>(null) }
    val density = context.resources.displayMetrics.density
    var styleRevision by remember { mutableIntStateOf(0) }
    DisposableEffect(view, owner) {
        var started = false
        var resumed = false
        fun start() {
            if (!started) {
                view.onStart()
                started = true
            }
        }
        fun resume() {
            start()
            if (!resumed) {
                view.onResume()
                resumed = true
            }
        }
        fun pause() {
            if (resumed) {
                view.onPause()
                resumed = false
            }
        }
        fun stop() {
            pause()
            if (started) {
                view.onStop()
                started = false
            }
        }
        val lifecycle = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> start()
                Lifecycle.Event.ON_RESUME -> resume()
                Lifecycle.Event.ON_PAUSE -> pause()
                Lifecycle.Event.ON_STOP -> stop()
                else -> Unit
            }
        }
        owner.lifecycle.addObserver(lifecycle)
        if (owner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) start()
        if (owner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) resume()
        view.addOnDidFailLoadingMapListener {
            if (!disposed) {
                error = "Basemap unavailable"
                fallback = true
            }
        }
        view.getMapAsync { ready ->
            if (!disposed) {
                map = ready
                ready.addOnMapClickListener { point ->
                    val pick = latestPick
                    if (pick != null) {
                        initialCamera.userMoved()
                        pick(point.latitude, point.longitude)
                        true
                    } else false
                }
                ready.moveCamera(
                    CameraUpdateFactory.newLatLngZoom(
                        observer?.let { LatLng(it.latitude, it.longitude) } ?: LatLng(0.0, 0.0),
                        if (onPick != null) 12.0 else 1.0,
                    )
                )
            }
        }
        onDispose {
            disposed = true
            owner.lifecycle.removeObserver(lifecycle)
            stop()
            view.onDestroy()
            map = null
        }
    }
    LaunchedEffect(mode, downloads.generation) {
        fallback = false
        error = ""
    }
    LaunchedEffect(map, mode, downloads.generation, fallback) {
        val ready = map ?: return@LaunchedEffect
        val revision = ++styleRevision
        val style =
            if (mode != BasemapMode.NONE && !fallback) Style.Builder().fromUri(BASEMAP_STYLE)
            else Style.Builder().fromJson(EMPTY_STYLE)
        phoneStyle = null
        ready.setStyle(style) { s ->
            if (!disposed && revision == styleRevision) {
                s.addSource(GeoJsonSource("satellite-track", latest))
                s.addLayer(
                    LineLayer("satellite-path", "satellite-track")
                        .withFilter(eq(geometryType(), literal("LineString")))
                        .withProperties(lineColor(latestColors.spectrumArgb), lineWidth(2f))
                )
                s.addLayer(
                    CircleLayer("satellite-trace-dots", "satellite-track")
                        .withFilter(eq(get("role"), literal("trace")))
                        .withProperties(circleColor(latestColors.spectrumArgb), circleRadius(2f))
                )
                s.addImage("satellite-icon", satelliteMapIcon(density, latestColors.markerArgb))
                s.addLayer(
                    SymbolLayer("satellite-subpoint", "satellite-track")
                        .withFilter(eq(get("role"), literal("current")))
                        .withProperties(
                            iconImage("satellite-icon"),
                            iconAllowOverlap(true),
                            iconIgnorePlacement(true),
                        )
                )
                s.addLayer(
                    CircleLayer("selected-landmark", "satellite-track")
                        .withFilter(eq(get("role"), literal("landmark")))
                        .withProperties(
                            circleColor("#ed9236"),
                            circleRadius(6f),
                            circleStrokeColor("#ffffff"),
                            circleStrokeWidth(2f),
                        )
                )
                phoneStyle = s
            }
        }
    }
    LaunchedEffect(colors, phoneStyle) {
        phoneStyle?.let { style ->
            style
                .getLayerAs<LineLayer>("satellite-path")
                ?.setProperties(lineColor(colors.spectrumArgb))
            style
                .getLayerAs<CircleLayer>("satellite-trace-dots")
                ?.setProperties(circleColor(colors.spectrumArgb))
            style.addImage("satellite-icon", satelliteMapIcon(density, colors.markerArgb))
        }
    }
    LaunchedEffect(map, json) {
        map?.style?.getSourceAs<GeoJsonSource>("satellite-track")?.setGeoJson(json)
    }
    LaunchedEffect(map, searchFocus) {
        val place = searchFocus ?: return@LaunchedEffect
        val ready = map ?: return@LaunchedEffect
        initialCamera.userMoved()
        ready.animateCamera(
            CameraUpdateFactory.newLatLngZoom(
                LatLng(place.latitude, place.longitude),
                maxOf(14.0, ready.cameraPosition.zoom),
            )
        )
        onSearchShown()
    }
    Column {
        Row {
            MapOptions(map)
            PhoneMapControl(map, phoneStyle, initialCamera, if (onPick == null) 2.5 else 12.0)
        }
        AndroidView(
            factory = {
                ExclusiveMapGestureFrame(it).apply {
                    addView(view, android.widget.FrameLayout.LayoutParams(-1, -1))
                }
            },
            modifier = Modifier.fillMaxWidth().height(220.dp),
        )
        Text(
            if (mode != BasemapMode.NONE)
                "${mode.label} · OpenFreeMap · © OpenMapTiles · © OpenStreetMap contributors"
            else "Offline track",
            style = MaterialTheme.typography.bodySmall,
        )
        if (error.isNotBlank()) Text(error, style = MaterialTheme.typography.bodySmall)
    }
}
