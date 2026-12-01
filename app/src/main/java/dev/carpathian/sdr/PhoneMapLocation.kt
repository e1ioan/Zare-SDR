package dev.carpathian.sdr

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.carpathian.sdr.core.satellite.Observer
import kotlin.math.roundToInt
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.Style
import org.maplibre.android.style.expressions.Expression.get
import org.maplibre.android.style.layers.PropertyFactory.*
import org.maplibre.android.style.layers.SymbolLayer
import org.maplibre.android.style.sources.GeoJsonSource
import org.maplibre.geojson.*

/** One initial camera move per map. A user gesture or explicit target always takes priority. */
internal class MapInitialCamera {
    private var pending = true

    fun requestCenter() {
        pending = true
    }

    fun userMoved() {
        pending = false
    }

    fun centerIfPending(): Boolean = pending.also { pending = false }
}

private const val PHONE_SOURCE = "phone-location"

internal fun phoneFeature(location: Observer?, heading: Int?): FeatureCollection {
    val features =
        location?.let {
            Feature.fromGeometry(Point.fromLngLat(it.longitude, it.latitude)).apply {
                addStringProperty(
                    "icon",
                    if (heading == null) "phone-position" else "phone-direction",
                )
                addNumberProperty("rotation", heading ?: 0)
            }
        }
    return FeatureCollection.fromFeatures(listOfNotNull(features))
}

private fun Style.addPhoneLayer(density: Float) {
    addImage("phone-position", phoneMapIcon(density, false))
    addImage("phone-direction", phoneMapIcon(density, true))
    addSource(GeoJsonSource(PHONE_SOURCE, phoneFeature(null, null)))
    addLayer(
        SymbolLayer(PHONE_SOURCE, PHONE_SOURCE)
            .withProperties(
                iconImage(get("icon")),
                iconRotate(get("rotation")),
                iconRotationAlignment("map"),
                iconAllowOverlap(true),
                iconIgnorePlacement(true),
            )
    )
}

private const val COARSE = Manifest.permission.ACCESS_COARSE_LOCATION

private fun Context.mayLocate() =
    ContextCompat.checkSelfPermission(this, COARSE) == PackageManager.PERMISSION_GRANTED

// Subscribe only while the map is resumed. All callbacks and disposal run on the main thread.
@SuppressLint("MissingPermission")
@Composable
private fun rememberMapFix(
    granted: Boolean,
    resumed: Boolean,
    attempt: Int,
): Pair<Observer?, String> {
    val context = LocalContext.current
    var fix by remember { mutableStateOf<Observer?>(null) }
    var status by remember { mutableStateOf("") }
    DisposableEffect(granted, resumed, attempt, context) {
        fix = null
        status = ""
        val manager = context.getSystemService(LocationManager::class.java)
        var active = granted && resumed && manager != null
        var newest = -1L
        fun accept(location: Location) {
            val time = location.elapsedRealtimeNanos
            if (
                !active ||
                    time <= newest ||
                    SystemClock.elapsedRealtimeNanos() - time !in 0L..300_000_000_000L
            )
                return
            val lat = location.latitude
            val lon = location.longitude
            if (lat !in -90.0..90.0 || lon !in -180.0..180.0) return
            newest = time
            fix = Observer(lat, lon)
            status = ""
        }
        val listener =
            object : LocationListener {
                override fun onLocationChanged(location: Location) = accept(location)

                override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}

                override fun onProviderEnabled(provider: String) {}

                override fun onProviderDisabled(provider: String) {
                    if (active && manager?.isLocationEnabledCompat() != true) {
                        fix = null
                        status = "Phone location is off"
                    }
                }
            }
        if (active && manager != null) {
            val candidates =
                listOf("fused", LocationManager.NETWORK_PROVIDER).filter {
                    it in manager.allProviders
                }
            var registered = false
            for (provider in candidates) {
                try {
                    manager.requestLocationUpdates(
                        provider,
                        15_000L,
                        20f,
                        listener,
                        Looper.getMainLooper(),
                    )
                    registered = true
                    if (manager.isProviderEnabled(provider))
                        manager.getLastKnownLocation(provider)?.let(::accept)
                } catch (_: SecurityException) {
                    // Some providers require finer access than our coarse-only grant.
                } catch (_: IllegalArgumentException) {}
            }
            if (fix == null)
                status =
                    if (!registered || !manager.isLocationEnabledCompat())
                        "Phone location unavailable"
                    else "Waiting for phone location"
        }
        onDispose {
            active = false
            if (granted && manager != null) runCatching { manager.removeUpdates(listener) }
        }
    }
    return fix to status
}

private fun LocationManager.isLocationEnabledCompat() =
    androidx.core.location.LocationManagerCompat.isLocationEnabled(this)

@Composable
internal fun PhoneMapControl(
    map: MapLibreMap?,
    style: Style?,
    initial: MapInitialCamera,
    zoom: Double,
) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var granted by remember { mutableStateOf(context.mayLocate()) }
    var resumed by remember {
        mutableStateOf(lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
    }
    var attempt by remember { mutableIntStateOf(0) }
    var centerRequest by remember { mutableIntStateOf(0) }
    fun requestCenter() {
        initial.requestCenter()
        centerRequest++
    }
    val permission =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
            granted = it
            if (it) requestCenter()
        }
    DisposableEffect(lifecycle) {
        val listener = LifecycleEventObserver { _, _ ->
            resumed = lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
            granted = context.mayLocate()
        }
        lifecycle.addObserver(listener)
        onDispose { lifecycle.removeObserver(listener) }
    }
    DisposableEffect(map) {
        val listener =
            MapLibreMap.OnCameraMoveStartedListener { reason ->
                if (reason == MapLibreMap.OnCameraMoveStartedListener.REASON_API_GESTURE) {
                    initial.userMoved()
                }
            }
        map?.addOnCameraMoveStartedListener(listener)
        onDispose { map?.removeOnCameraMoveStartedListener(listener) }
    }
    val (fix, status) = rememberMapFix(granted, resumed && map != null, attempt)
    LaunchedEffect(map, fix, centerRequest) {
        if (map != null && fix != null) {
            if (initial.centerIfPending()) {
                map.moveCamera(
                    CameraUpdateFactory.newLatLngZoom(
                        LatLng(fix.latitude, fix.longitude),
                        if (centerRequest > 0) maxOf(map.cameraPosition.zoom, zoom) else zoom,
                    )
                )
            }
        }
    }
    PhoneMarker(style, if (granted && resumed) fix else null)
    androidx.compose.foundation.layout.Column {
        TextButton(
            onClick = {
                if (granted) {
                    requestCenter()
                    if (fix == null) attempt++
                } else permission.launch(COARSE)
            }
        ) {
            Text(if (granted) "My location" else "Use phone location")
        }
        if (granted && status.isNotEmpty())
            Text(status, style = MaterialTheme.typography.labelSmall)
    }
}

@Composable
private fun PhoneMarker(style: Style?, fix: Observer?) {
    val density = LocalContext.current.resources.displayMetrics.density
    val direction = rememberSatelliteHeading(style != null && fix != null, fix)
    val heading = direction.degrees?.takeIf { direction.reliable }?.roundToInt()?.mod(360)
    LaunchedEffect(style, fix, heading) {
        if (style?.isFullyLoaded == true) {
            if (style.getSource(PHONE_SOURCE) == null) style.addPhoneLayer(density)
            style.getSourceAs<GeoJsonSource>(PHONE_SOURCE)?.setGeoJson(phoneFeature(fix, heading))
        }
    }
}
