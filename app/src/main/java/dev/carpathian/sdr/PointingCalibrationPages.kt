package dev.carpathian.sdr

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.carpathian.sdr.core.satellite.Observer
import dev.carpathian.sdr.core.satellite.pointing.*
import java.time.Instant
import kotlinx.coroutines.*

@Composable
internal fun PointingReferenceList(
    site: Observer?,
    now: Instant,
    onChoose: (SkyReference) -> Unit,
    onLandmark: () -> Unit,
) {
    var problem by remember { mutableStateOf<String?>(null) }
    val references by
        produceState<List<SkyReference>>(emptyList(), site, now.epochSecond / 5) {
            value =
                withContext(Dispatchers.Default) {
                    if (site == null) emptyList()
                    else
                        try {
                            ReferenceSky.aboveHorizon(now, site)
                        } catch (e: Exception) {
                            problem = e.message
                            emptyList()
                        }
                }
        }
    Text("Calibrate", style = MaterialTheme.typography.titleLarge)
    Text(
        "Above the horizon does not guarantee visibility: daylight, cloud and obstructions matter."
    )
    problem?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    if (references.isEmpty()) Text("No celestial references available")
    references.forEach { r ->
        OutlinedCard(onClick = { onChoose(r) }) {
            Column(Modifier.fillMaxWidth().padding(12.dp)) {
                Text(r.name, style = MaterialTheme.typography.titleMedium)
                Text("Az %.1f° · El %.1f°".format(r.direction.azimuth, r.direction.elevation))
                if (r.direction.elevation !in 10.0..75.0)
                    Text(
                        "Choose 10–75° elevation for calibration",
                        style = MaterialTheme.typography.bodySmall,
                    )
            }
        }
    }
    Button(onClick = onLandmark, enabled = site != null) { Text("Select map landmark") }
}

@Composable
internal fun PointingLandmarkPage(site: Observer?, choose: (LandmarkDirection) -> Unit) {
    var latitude by rememberSaveable { mutableStateOf<Double?>(null) }
    var longitude by rememberSaveable { mutableStateOf<Double?>(null) }
    var searchFocus by remember { mutableStateOf<LandmarkResult?>(null) }
    fun pick(lat: Double, lon: Double) {
        latitude = lat
        longitude = lon
    }
    val validation =
        remember(latitude, longitude, site) {
            val lat = latitude
            val lon = longitude
            if (lat == null || lon == null || site == null) null
            else runCatching { landmarkDirection(site, lat, lon) }
        }
    val direction = validation?.getOrNull()
    Text("Select a known visible landmark", style = MaterialTheme.typography.titleLarge)
    Text(
        "Tap a distant landmark (200 m–200 km). Observer/location error affects the bearing. No landmark elevation is assumed."
    )
    LandmarkSearch(site) { place ->
        pick(place.latitude, place.longitude)
        searchFocus = place
    }
    SatelliteTrackMap(
        emptyList(),
        site,
        null,
        landmark = latitude?.let { lat -> longitude?.let { lat to it } },
        searchFocus = searchFocus,
        onSearchShown = { searchFocus = null },
        onPick = { lat, lon ->
            searchFocus = null
            pick(lat, lon)
        },
    )
    validation?.exceptionOrNull()?.message?.let {
        Text(it, color = MaterialTheme.colorScheme.error)
    }
    direction?.let { Text("True bearing %.1f° · %.0f m".format(it.azimuth, it.distanceM)) }
    Button(onClick = { direction?.let(choose) }, enabled = direction != null) {
        Text("Use landmark · heading only")
    }
}
