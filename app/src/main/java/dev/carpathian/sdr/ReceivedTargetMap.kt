package dev.carpathian.sdr

import android.content.ComponentCallbacks
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.graphics.createBitmap
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.carpathian.sdr.core.decoders.ReceivedKind
import dev.carpathian.sdr.core.decoders.ReceivedTarget
import org.json.JSONArray
import org.json.JSONObject
import org.maplibre.android.MapLibre
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.geometry.LatLngBounds
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Style
import org.maplibre.android.module.http.HttpRequestUtil
import org.maplibre.android.style.expressions.Expression.*
import org.maplibre.android.style.layers.CircleLayer
import org.maplibre.android.style.layers.LineLayer
import org.maplibre.android.style.layers.PropertyFactory.*
import org.maplibre.android.style.layers.SymbolLayer
import org.maplibre.android.style.sources.GeoJsonSource

internal const val EMPTY_STYLE =
    """{"version":8,"sources":{},"layers":[{"id":"background","type":"background","paint":{"background-color":"#13232f"}}]}"""

internal object ReceivedMaps {
    private var initialized = false

    @Synchronized
    fun initialize(context: android.content.Context) {
        if (initialized) return
        MapLibre.getInstance(context.applicationContext)
        HttpRequestUtil.setOkHttpClient(MapNetworking.client)
        initialized = true
    }
}

internal fun mapLabelBitmap(name: String, density: Float): Bitmap {
    val scale = density.coerceIn(1f, 4f)
    val paint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = 12f * scale
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
    val text = name.take(32)
    val width = kotlin.math.ceil(paint.measureText(text) + 12f * scale).toInt().coerceAtLeast(1)
    val height =
        kotlin.math
            .ceil((paint.fontMetrics.descent - paint.fontMetrics.ascent) + 8f * scale)
            .toInt()
            .coerceAtLeast(1)
    return createBitmap(width, height).apply {
        this.density = (160 * scale).toInt()
        val canvas = Canvas(this)
        paint.color = android.graphics.Color.argb(225, 12, 27, 38)
        canvas.drawRoundRect(
            0f,
            0f,
            width.toFloat(),
            height.toFloat(),
            4f * scale,
            4f * scale,
            paint,
        )
        paint.color = android.graphics.Color.WHITE
        canvas.drawText(text, 6f * scale, 4f * scale - paint.fontMetrics.ascent, paint)
    }
}

private fun labelId(id: String) = "received-label:$id"

private fun JSONObject.marker(kind: ReceivedKind, bearing: Double?) = apply {
    put("entityIcon", "received-kind-${kind.name}")
    put("oriented", bearing != null)
    put("rotation", bearing ?: 0.0)
}

internal fun focusGeoJson(
    focus: ReceivedMapFocus?,
    targets: List<ReceivedTarget> = emptyList(),
): String {
    val features = JSONArray()
    focus?.let { f ->
        features.put(
            JSONObject()
                .put("type", "Feature")
                .put(
                    "properties",
                    JSONObject()
                        .put("id", f.id)
                        .put("name", f.name)
                        .put("labelIcon", labelId(f.id))
                        .marker(f.kind, f.bearing)
                        .put(
                            "showIcon",
                            targets.none { it.kind == f.kind && it.position == f.position },
                        ),
                )
                .put(
                    "geometry",
                    JSONObject()
                        .put("type", "Point")
                        .put(
                            "coordinates",
                            JSONArray().put(f.position.longitude).put(f.position.latitude),
                        ),
                )
        )
    }
    return JSONObject().put("type", "FeatureCollection").put("features", features).toString()
}

internal fun targetGeoJson(targets: List<ReceivedTarget>, trails: Boolean): String {
    val features = JSONArray()
    targets.forEach { t ->
        val p = t.position ?: return@forEach
        val coordinates =
            if (trails) {
                if (t.trail.size < 2) return@forEach
                JSONArray().apply {
                    t.trail.forEach { put(JSONArray().put(it.longitude).put(it.latitude)) }
                }
            } else JSONArray().put(p.longitude).put(p.latitude)
        features.put(
            JSONObject()
                .put("type", "Feature")
                .put(
                    "properties",
                    JSONObject()
                        .put("id", t.id)
                        .put("name", t.name)
                        .put(
                            "opacity",
                            if (
                                t.sonde?.let {
                                    it.position?.let { p ->
                                        it.trail.isEmpty() ||
                                            it.lastHeard.source != p.source ||
                                            it.lastHeard.sample - p.sample >
                                                30L * it.lastHeard.source.sampleRate
                                    } == true
                                } == true ||
                                    t.aircraft?.let {
                                        it.position?.let { p ->
                                            it.trail.isEmpty() ||
                                                it.lastHeard.sample - p.sample >
                                                    60L * it.lastHeard.source.sampleRate
                                        } == true
                                    } == true
                            )
                                .4
                            else 1.0,
                        )
                        .put("kind", t.kind.name)
                        .marker(t.kind, if (trails) null else targetMapBearing(t))
                        .put("labelIcon", labelId(t.id)),
                )
                .put(
                    "geometry",
                    JSONObject()
                        .put("type", if (trails) "LineString" else "Point")
                        .put("coordinates", coordinates),
                )
        )
    }
    return JSONObject().put("type", "FeatureCollection").put("features", features).toString()
}

private fun Style.addMarkerLayers(source: String, layer: String, focus: Boolean = false) {
    for (oriented in listOf(false, true)) {
        val direction = eq(get("oriented"), literal(oriented))
        val filter = if (focus) all(direction, eq(get("showIcon"), literal(true))) else direction
        val symbols =
            SymbolLayer(if (oriented) "$layer-course" else layer, source)
                .withFilter(filter)
                .withProperties(
                    iconImage(get("entityIcon")),
                    iconRotate(get("rotation")),
                    iconRotationAlignment(if (oriented) "map" else "viewport"),
                    iconAllowOverlap(true),
                )
        if (!focus) symbols.setProperties(iconOpacity(get("opacity")))
        addLayer(symbols)
    }
}

/** Native view only while visible; packet/session ownership is outside Compose. */
@Composable
internal fun ReceivedTargetMap(
    targets: List<ReceivedTarget>,
    modifier: Modifier,
    focus: ReceivedMapFocus? = null,
    onSelect: (String) -> Unit,
) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val offlineMaps = remember { OfflineMaps.get(context) }
    val mode by offlineMaps.mode.collectAsState()
    val downloads by offlineMaps.state.collectAsState()
    var fallback by remember { mutableStateOf(false) }
    var retry by remember { mutableIntStateOf(0) }
    var error by remember { mutableStateOf<String?>(null) }
    var map by remember { mutableStateOf<MapLibreMap?>(null) }
    val initialCamera = remember { MapInitialCamera() }
    var phoneStyle by remember { mutableStateOf<Style?>(null) }
    var loaded by remember { mutableIntStateOf(0) }
    var styleRevision by remember { mutableIntStateOf(0) }
    val select by rememberUpdatedState(onSelect)
    val currentTargets by rememberUpdatedState(targets)
    val currentFocus by rememberUpdatedState(focus)
    val images = remember { mutableMapOf<String, String>() }
    fun updateLabels(style: Style) {
        val wanted =
            currentTargets
                .filter { it.position != null }
                .associate { labelId(it.id) to it.name }
                .toMutableMap()
        currentFocus?.let { wanted[labelId(it.id)] = it.name }
        (images.keys - wanted.keys).forEach {
            style.removeImage(it)
            images.remove(it)
        }
        wanted.forEach { (id, name) ->
            if (images[id] != name) {
                style.addImage(id, mapLabelBitmap(name, context.resources.displayMetrics.density))
                images[id] = name
            }
        }
    }
    val mapView = remember {
        ReceivedMaps.initialize(context)
        MapView(context).apply { onCreate(null) }
    }
    val points = remember(targets) { targetGeoJson(targets, false) }
    val lines = remember(targets) { targetGeoJson(targets, true) }
    val latestPoints by rememberUpdatedState(points)
    val latestLines by rememberUpdatedState(lines)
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
                error = "Basemap unavailable: ${message.take(120)}"
                fallback = true
            }
        }
        mapView.getMapAsync { ready ->
            if (!disposed) {
                map = ready
                ready.moveCamera(CameraUpdateFactory.newLatLngZoom(LatLng(0.0, 0.0), 1.0))
                ready.addOnMapClickListener { latLng ->
                    val feature =
                        ready
                            .queryRenderedFeatures(
                                ready.projection.toScreenLocation(latLng),
                                "received-focus-labels",
                                "received-focus-point",
                                "received-labels",
                                "received-entities",
                                "received-entities-course",
                                "received-focus-icon",
                                "received-focus-icon-course",
                            )
                            .firstOrNull()
                    feature?.getStringProperty("id")?.let { select(it) }
                    feature != null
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
        error = null
    }
    LaunchedEffect(map, mode, downloads.generation, fallback, retry) {
        val ready = map ?: return@LaunchedEffect
        phoneStyle = null
        loaded = 0
        val revision = ++styleRevision
        val style =
            if (mode != BasemapMode.NONE && !fallback) Style.Builder().fromUri(BASEMAP_STYLE)
            else Style.Builder().fromJson(EMPTY_STYLE)
        ready.setStyle(style) { s ->
            if (!disposed && styleRevision == revision) {
                images.clear()
                updateLabels(s)
                ReceivedKind.entries.forEach { kind ->
                    s.addImage(
                        "received-kind-${kind.name}",
                        entityBitmap(kind, context.resources.displayMetrics.density),
                    )
                }
                s.addSource(GeoJsonSource("received-trails", latestLines))
                s.addLayer(
                    LineLayer("received-lines", "received-trails")
                        .withProperties(lineColor("#4dd3e4"), lineWidth(2f), lineOpacity(.6f))
                )
                s.addSource(GeoJsonSource("received-targets", latestPoints))
                s.addMarkerLayers("received-targets", "received-entities")
                s.addLayer(
                    SymbolLayer("received-labels", "received-targets")
                        .withProperties(
                            iconImage(get("labelIcon")),
                            iconAnchor("left"),
                            iconOffset(arrayOf(17f, 0f)),
                            iconAllowOverlap(false),
                        )
                )
                s.addSource(
                    GeoJsonSource("received-focus", focusGeoJson(currentFocus, currentTargets))
                )
                s.addLayer(
                    CircleLayer("received-focus-point", "received-focus")
                        .withProperties(
                            circleOpacity(0f),
                            circleRadius(16f),
                            circleStrokeColor("#ffc857"),
                            circleStrokeWidth(2f),
                        )
                )
                s.addMarkerLayers("received-focus", "received-focus-icon", focus = true)
                s.addLayer(
                    SymbolLayer("received-focus-labels", "received-focus")
                        .withProperties(
                            iconImage(get("labelIcon")),
                            iconAnchor("left"),
                            iconOffset(arrayOf(17f, 0f)),
                            iconAllowOverlap(true),
                        )
                )
                phoneStyle = s
                loaded++
            }
        }
    }
    LaunchedEffect(points, lines, focus, loaded) {
        if (loaded > 0)
            map?.style?.let { style ->
                updateLabels(style)
                style
                    .getSourceAs<GeoJsonSource>("received-focus")
                    ?.setGeoJson(focusGeoJson(focus, targets))
                style.getSourceAs<GeoJsonSource>("received-targets")?.setGeoJson(points)
                style.getSourceAs<GeoJsonSource>("received-trails")?.setGeoJson(lines)
            }
    }
    LaunchedEffect(map, focus?.request) {
        val ready = map ?: return@LaunchedEffect
        focus?.position?.let { p ->
            initialCamera.userMoved()
            ready.animateCamera(
                CameraUpdateFactory.newLatLngZoom(
                    LatLng(p.latitude.coerceIn(-85.05112878, 85.05112878), p.longitude),
                    maxOf(ready.cameraPosition.zoom, 11.0),
                )
            )
        }
    }
    Column(modifier) {
        focus?.let {
            Text(
                "${it.name} · %.5f, %.5f"
                    .format(java.util.Locale.US, it.position.latitude, it.position.longitude),
                fontSize = 11.sp,
                maxLines = 1,
            )
        }
        Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            MapOptions(map)
            PhoneMapControl(map, phoneStyle, initialCamera, 8.0)
            Spacer(Modifier.weight(1f))
            TextButton(
                onClick = {
                    initialCamera.userMoved()
                    val positions = currentTargets.mapNotNull { it.position }
                    if (positions.size == 1)
                        map?.animateCamera(
                            CameraUpdateFactory.newLatLngZoom(
                                LatLng(positions[0].latitude, positions[0].longitude),
                                10.0,
                            )
                        )
                    else if (positions.isNotEmpty())
                        map?.animateCamera(
                            CameraUpdateFactory.newLatLngBounds(
                                LatLngBounds.Builder()
                                    .includes(positions.map { LatLng(it.latitude, it.longitude) })
                                    .build(),
                                40,
                            )
                        )
                },
                enabled = targets.any { it.position != null },
            ) {
                Text("Fit")
            }
        }
        if (mode == BasemapMode.OFFLINE)
            Text("Offline basemap · downloaded areas only", fontSize = 11.sp)
        error?.let {
            Text(it, fontSize = 11.sp)
            TextButton(
                onClick = {
                    error = null
                    fallback = false
                    retry++
                }
            ) {
                Text("Retry basemap")
            }
        }
        AndroidView(
            factory = { mapView },
            modifier = Modifier.fillMaxWidth().weight(1f).heightIn(min = 40.dp),
        )
        Text(
            "Tap a marker for details. Position age follows received position reports.",
            fontSize = 10.sp,
        )
        Text(
            "MapLibre · OpenFreeMap · © OpenMapTiles · © OpenStreetMap contributors",
            fontSize = 10.sp,
        )
    }
}
