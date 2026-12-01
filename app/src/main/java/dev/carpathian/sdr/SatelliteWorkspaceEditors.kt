package dev.carpathian.sdr

import android.Manifest
import android.content.pm.PackageManager
import android.location.LocationManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.carpathian.sdr.core.DemodMode
import dev.carpathian.sdr.core.satellite.*
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.math.*
import kotlinx.coroutines.*

@Composable
internal fun SatelliteTextDialog(
    title: String,
    initial: String,
    dismiss: () -> Unit,
    multiline: Boolean = false,
    save: (String) -> Unit,
) {
    var value by remember { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(title) },
        text = {
            OutlinedTextField(
                value,
                { value = it },
                singleLine = !multiline,
                modifier = Modifier.fillMaxWidth().heightIn(max = 320.dp),
            )
        },
        confirmButton = {
            LiveImageLayerAnchor()
            TextButton(onClick = { save(value) }, enabled = value.isNotBlank()) { Text("Apply") }
        },
        dismissButton = { TextButton(onClick = dismiss) { Text("Cancel") } },
    )
}

@Composable
internal fun ObserverEditor(
    data: SatelliteData,
    dismiss: () -> Unit,
    save: (Observer, Double, Int) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var lat by remember { mutableStateOf(data.observer?.latitude?.toString() ?: "") }
    var lon by remember { mutableStateOf(data.observer?.longitude?.toString() ?: "") }
    var alt by remember { mutableStateOf(data.observer?.altitudeM?.toString() ?: "0") }
    var min by remember { mutableStateOf(data.minimumElevation.toString()) }
    var hours by remember { mutableStateOf(data.predictionHours.toString()) }
    var issue by remember { mutableStateOf("") }
    fun location() {
        scope.launch {
            try {
                val manager = context.getSystemService(LocationManager::class.java)
                val result =
                    withTimeoutOrNull(15000) {
                        kotlinx.coroutines.suspendCancellableCoroutine<
                            android.location.Location?
                        > { c ->
                            val signal = androidx.core.os.CancellationSignal()
                            c.invokeOnCancellation { signal.cancel() }
                            androidx.core.location.LocationManagerCompat.getCurrentLocation(
                                manager,
                                LocationManager.NETWORK_PROVIDER,
                                signal,
                                ContextCompat.getMainExecutor(context),
                            ) { l ->
                                if (c.isActive) c.resumeWith(Result.success(l))
                            }
                        }
                    }
                if (result == null)
                    issue = "Device location unavailable; enter coordinates manually"
                else {
                    lat = result.latitude.toString()
                    lon = result.longitude.toString()
                    issue = "Device coordinates set. Enter WGS84 ellipsoid altitude manually."
                }
            } catch (e: Exception) {
                issue = "Location unavailable; manual entry works: ${e.message}"
            }
        }
    }
    val permission =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) location()
            else issue = "Location permission denied; enter coordinates manually"
        }
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text("Observer") },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    lat,
                    { lat = it },
                    label = { Text("Latitude (degrees)") },
                    singleLine = true,
                )
                OutlinedTextField(
                    lon,
                    { lon = it },
                    label = { Text("Longitude (degrees)") },
                    singleLine = true,
                )
                OutlinedTextField(
                    alt,
                    { alt = it },
                    label = { Text("WGS84 ellipsoid altitude (metres)") },
                    singleLine = true,
                )
                OutlinedTextField(
                    min,
                    { min = it },
                    label = { Text("Minimum elevation (0–89°)") },
                    singleLine = true,
                )
                OutlinedTextField(
                    hours,
                    { hours = it },
                    label = { Text("Prediction horizon (1–168 h)") },
                    singleLine = true,
                )
                TextButton(
                    onClick = {
                        if (
                            ContextCompat.checkSelfPermission(
                                context,
                                Manifest.permission.ACCESS_COARSE_LOCATION,
                            ) == PackageManager.PERMISSION_GRANTED
                        )
                            location()
                        else permission.launch(Manifest.permission.ACCESS_COARSE_LOCATION)
                    }
                ) {
                    Text("Use device location")
                }
                Text(issue)
            }
        },
        confirmButton = {
            LiveImageLayerAnchor()
            TextButton(
                onClick = {
                    runCatching {
                            val o = Observer(lat.toDouble(), lon.toDouble(), alt.toDouble())
                            val e = min.toDouble()
                            val h = hours.toInt()
                            require(e in 0.0..89.0 && h in 1..168)
                            save(o, e, h)
                        }
                        .onFailure { issue = "Invalid observer or prediction settings" }
                }
            ) {
                Text("Save")
            }
        },
        dismissButton = { TextButton(onClick = dismiss) { Text("Cancel") } },
    )
}

@Composable
internal fun ProfileEditor(
    existing: SatelliteProfile?,
    dismiss: () -> Unit,
    save: (SatelliteProfile) -> Unit,
) {
    var label by remember { mutableStateOf(existing?.label ?: "") }
    var frequencyMhz by remember {
        mutableStateOf(existing?.downlinkHz?.let { satelliteUnitInput(it, 6) } ?: "")
    }
    var mode by remember { mutableStateOf(existing?.mode ?: DemodMode.NFM) }
    var bandwidthKhz by remember {
        mutableStateOf(satelliteUnitInput((existing?.bandwidthHz ?: 25000).toLong(), 3))
    }
    var decoder by remember { mutableStateOf(existing?.decoder) }
    var reference by remember { mutableStateOf(existing?.reference ?: "User entered") }
    var date by remember {
        mutableStateOf(existing?.referenceDate ?: java.time.LocalDate.now().toString())
    }
    var notes by remember { mutableStateOf(existing?.notes ?: "") }
    var issue by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text("Receive profile") },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    label,
                    { label = it },
                    label = { Text("Label") },
                    singleLine = true,
                )
                OutlinedTextField(
                    frequencyMhz,
                    { frequencyMhz = it },
                    label = { Text("Downlink (MHz)") },
                    singleLine = true,
                )
                FlowRow {
                    DemodMode.entries.forEach { m ->
                        FilterChip(
                            selected = m == mode,
                            onClick = {
                                mode = m
                                bandwidthKhz =
                                    when (m) {
                                        DemodMode.WFM -> "200"
                                        DemodMode.NFM -> "25"
                                        DemodMode.AM -> "10"
                                        else -> "2.8"
                                    }
                            },
                            label = { Text(m.name) },
                        )
                    }
                }
                OutlinedTextField(
                    bandwidthKhz,
                    { bandwidthKhz = it },
                    label = { Text("Bandwidth (kHz)") },
                    singleLine = true,
                )
                FlowRow {
                    listOf(null, "SSTV", "APRS").forEach { d ->
                        FilterChip(
                            selected = decoder == d,
                            onClick = { decoder = d },
                            label = { Text(d ?: "No decoder") },
                        )
                    }
                }
                OutlinedTextField(
                    reference,
                    { reference = it },
                    label = { Text("Source/reference") },
                )
                OutlinedTextField(date, { date = it }, label = { Text("Reference date") })
                OutlinedTextField(
                    notes,
                    { notes = it },
                    label = { Text("Notes / schedule dependence") },
                )
                Text(issue)
            }
        },
        confirmButton = {
            LiveImageLayerAnchor()
            TextButton(
                onClick = {
                    runCatching {
                            save(
                                SatelliteProfile(
                                    existing?.id ?: java.util.UUID.randomUUID().toString(),
                                    label.trim(),
                                    requireNotNull(satelliteParseUnit(frequencyMhz, 6)) {
                                        "Enter MHz with at most six decimals"
                                    },
                                    mode,
                                    Math.toIntExact(
                                        requireNotNull(satelliteParseUnit(bandwidthKhz, 3)) {
                                            "Enter a bandwidth in kHz"
                                        }
                                    ),
                                    decoder,
                                    reference,
                                    date,
                                    notes,
                                )
                            )
                        }
                        .onFailure { issue = it.message ?: "Invalid profile" }
                }
            ) {
                Text("Save")
            }
        },
        dismissButton = { TextButton(onClick = dismiss) { Text("Cancel") } },
    )
}
