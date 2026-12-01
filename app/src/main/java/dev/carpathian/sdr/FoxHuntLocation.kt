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
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.carpathian.sdr.core.foxhunt.GeoPoint

internal enum class FoxLocationAccess {
    NONE,
    APPROXIMATE,
    PRECISE,
}

/** A fix keeps its reported accuracy and age; marks never pretend a coarse fix is precise. */
internal data class FoxFixSample(
    val position: GeoPoint,
    val accuracyM: Double,
    val altitudeM: Double,
    val elapsedNanos: Long,
    val utcMillis: Long,
) {
    fun ageSeconds(nowNanos: Long = SystemClock.elapsedRealtimeNanos()) =
        (nowNanos - elapsedNanos) / 1e9

    /** Recent enough to stand for "where I am now" for a mark or the arrow. */
    fun current(nowNanos: Long = SystemClock.elapsedRealtimeNanos()) =
        foxFresh(nowNanos - elapsedNanos, 120_000_000_000L)
}

internal data class FoxLocationState(
    val access: FoxLocationAccess,
    val fix: FoxFixSample?,
    val status: String,
    /** Asks for precise location. Approximate stays usable when the user declines. */
    val requestPrecise: () -> Unit,
    val requestApproximate: () -> Unit,
)

internal fun Context.foxLocationAccess(): FoxLocationAccess =
    when {
        ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED -> FoxLocationAccess.PRECISE
        ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED -> FoxLocationAccess.APPROXIMATE
        else -> FoxLocationAccess.NONE
    }

/**
 * Location only while the fox hunt is visible and resumed. Precise location is requested only by
 * an explicit fox-hunt action; GPS is used only when it was granted. Nothing here is logged.
 */
@SuppressLint("MissingPermission")
@Composable
internal fun rememberFoxLocation(active: Boolean): FoxLocationState {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var access by remember { mutableStateOf(context.foxLocationAccess()) }
    var fix by remember { mutableStateOf<FoxFixSample?>(null) }
    var status by remember { mutableStateOf("") }
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) access = context.foxLocationAccess()
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    val launcher =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            access = context.foxLocationAccess()
        }
    DisposableEffect(active, access, context) {
        val manager = context.getSystemService(LocationManager::class.java)
        var live = active && access != FoxLocationAccess.NONE && manager != null
        var newest = -1L
        fun accept(location: Location) {
            val time = location.elapsedRealtimeNanos
            if (!live || time <= newest) return
            if (SystemClock.elapsedRealtimeNanos() - time !in 0L..300_000_000_000L) return
            if (location.latitude !in -90.0..90.0 || location.longitude !in -180.0..180.0) return
            // Without a reported accuracy the fix cannot weight a bearing; treat it as coarse.
            val accuracy =
                if (location.hasAccuracy() && location.accuracy.isFinite() && location.accuracy > 0)
                    location.accuracy.toDouble()
                else 3_000.0
            val current = fix
            // A fresh coarse fix must not replace a recent, much better one.
            if (
                current != null &&
                    current.accuracyM * 4 < accuracy &&
                    (time - current.elapsedNanos) < 20_000_000_000L
            )
                return
            newest = time
            fix =
                FoxFixSample(
                    GeoPoint(location.latitude, location.longitude),
                    accuracy,
                    if (location.hasAltitude()) location.altitude.coerceIn(-500.0, 10_000.0) else 0.0,
                    time,
                    location.time,
                )
            status = ""
        }
        val listener =
            object : LocationListener {
                override fun onLocationChanged(location: Location) = accept(location)

                override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}

                override fun onProviderEnabled(provider: String) {}

                override fun onProviderDisabled(provider: String) {}
            }
        if (live && manager != null) {
            val providers =
                buildList {
                        add("fused")
                        if (access == FoxLocationAccess.PRECISE) add(LocationManager.GPS_PROVIDER)
                        add(LocationManager.NETWORK_PROVIDER)
                    }
                    .filter { it in manager.allProviders }
            var registered = false
            for (provider in providers) {
                try {
                    manager.requestLocationUpdates(provider, 1_000L, 0f, listener, Looper.getMainLooper())
                    registered = true
                    if (manager.isProviderEnabled(provider))
                        manager.getLastKnownLocation(provider)?.let(::accept)
                } catch (_: SecurityException) {} catch (_: IllegalArgumentException) {}
            }
            status =
                when {
                    !registered ||
                        !androidx.core.location.LocationManagerCompat.isLocationEnabled(manager) ->
                        "Phone location is off — place your point on the map"
                    fix == null -> "Waiting for location"
                    else -> ""
                }
        } else if (access == FoxLocationAccess.NONE) status = "No location permission"
        onDispose {
            live = false
            if (manager != null) runCatching { manager.removeUpdates(listener) }
        }
    }
    return FoxLocationState(
        access,
        fix,
        status,
        requestPrecise = {
            launcher.launch(
                arrayOf(
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION,
                )
            )
        },
        requestApproximate = { launcher.launch(arrayOf(Manifest.permission.ACCESS_COARSE_LOCATION)) },
    )
}
