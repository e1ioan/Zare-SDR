package dev.carpathian.sdr

import android.content.Context
import android.location.Address
import android.location.Geocoder
import android.os.Build
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.input.ImeAction
import dev.carpathian.sdr.core.satellite.Observer
import java.io.IOException
import java.util.Locale
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.*

internal data class LandmarkResult(val label: String, val latitude: Double, val longitude: Double)

private val coordinatePair =
    Regex("""^\s*([+-]?(?:\d+(?:\.\d*)?|\.\d+))\s*[,;]\s*([+-]?(?:\d+(?:\.\d*)?|\.\d+))\s*$""")

internal fun landmarkCoordinates(text: String): LandmarkResult? {
    val pair = coordinatePair.matchEntire(text) ?: return null
    val lat = pair.groupValues[1].toDouble()
    val lon = pair.groupValues[2].toDouble()
    require(lat in -90.0..90.0 && lon in -180.0..180.0) {
        "Enter a latitude from −90 to 90 and a longitude from −180 to 180."
    }
    return LandmarkResult(text.trim(), lat, lon)
}

@Suppress("DEPRECATION")
private suspend fun placeNames(context: Context, query: String): List<Address> {
    if (!Geocoder.isPresent())
        throw IOException(
            "Place search is unavailable on this phone. Enter coordinates or tap the map."
        )
    val coder = Geocoder(context, Locale.getDefault())
    if (Build.VERSION.SDK_INT < 33)
        return runInterruptible(Dispatchers.IO) { coder.getFromLocationName(query, 8).orEmpty() }
    return suspendCancellableCoroutine { c ->
        coder.getFromLocationName(
            query,
            8,
            object : Geocoder.GeocodeListener {
                override fun onGeocode(addresses: MutableList<Address>) {
                    if (c.isActive) c.resume(addresses)
                }

                override fun onError(errorMessage: String?) {
                    if (c.isActive)
                        c.resumeWithException(
                            IOException(
                                "Place search unavailable. Enter coordinates or tap the map."
                            )
                        )
                }
            },
        )
    }
}

internal suspend fun searchLandmarkNames(
    term: String,
    site: Observer?,
    mode: BasemapMode,
    lookup: suspend (String) -> List<Address>,
): List<LandmarkResult> {
    require(mode == BasemapMode.ONLINE) {
        "Place names need Online map mode. Enter latitude, longitude or tap the map."
    }
    val addresses =
        withTimeoutOrNull(15_000) { lookup(term) }
            ?: throw IOException("Place search timed out. Try again or tap the map.")
    return addresses
        .filter { it.hasLatitude() && it.hasLongitude() }
        .map {
            LandmarkResult(
                it.getAddressLine(0) ?: it.featureName ?: term,
                it.latitude,
                it.longitude,
            )
        }
        .filter { it.latitude in -90.0..90.0 && it.longitude in -180.0..180.0 }
        .distinctBy { it.latitude to it.longitude }
        .sortedBy { place ->
            if (site == null) 0f
            else
                FloatArray(1)
                    .also {
                        android.location.Location.distanceBetween(
                            site.latitude,
                            site.longitude,
                            place.latitude,
                            place.longitude,
                            it,
                        )
                    }[0]
        }
}

@Composable
internal fun LandmarkSearch(site: Observer?, select: (LandmarkResult) -> Unit) {
    val context = LocalContext.current
    val keyboard = LocalSoftwareKeyboardController.current
    val scope = rememberCoroutineScope()
    val store = remember { OfflineMaps.get(context) }
    val mode by store.mode.collectAsState()
    var query by rememberSaveable { mutableStateOf("") }
    var job by remember { mutableStateOf<Job?>(null) }
    var results by remember { mutableStateOf(emptyList<LandmarkResult>()) }
    var message by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    fun clear() {
        job?.cancel()
        busy = false
        results = emptyList()
        message = ""
    }
    DisposableEffect(mode) { onDispose { clear() } }
    fun search() {
        val term = query.trim()
        if (busy || term.isEmpty()) return
        clear()
        keyboard?.hide()
        job =
            scope.launch {
                try {
                    val point = landmarkCoordinates(term)
                    if (point != null) {
                        select(point)
                        return@launch
                    }
                    busy = true
                    results = searchLandmarkNames(term, site, mode) { placeNames(context, it) }
                    if (results.isEmpty())
                        message = "No places found. Include the town or tap the map."
                } catch (e: CancellationException) {
                    throw e
                } catch (e: IllegalArgumentException) {
                    message = e.message ?: "Invalid location"
                } catch (e: IOException) {
                    message =
                        e.message ?: "Place search unavailable. Enter coordinates or tap the map."
                } catch (_: RuntimeException) {
                    message = "Place search unavailable. Enter coordinates or tap the map."
                } finally {
                    if (isActive) busy = false
                }
            }
    }
    OutlinedTextField(
        query,
        {
            query = it.take(200)
            clear()
        },
        modifier = Modifier.fillMaxWidth(),
        singleLine = true,
        label = { Text("Place name or latitude, longitude") },
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        keyboardActions = KeyboardActions(onSearch = { search() }),
    )
    TextButton(onClick = ::search, enabled = query.isNotBlank() && !busy) {
        Text(if (busy) "Searching…" else "Search")
    }
    if (message.isNotEmpty()) Text(message, style = MaterialTheme.typography.bodySmall)
    results.forEach { place ->
        TextButton(
            onClick = {
                select(place)
                clear()
            }
        ) {
            Text(place.label)
        }
    }
}
