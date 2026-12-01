package dev.carpathian.sdr

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import java.util.Locale
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.geometry.LatLngBounds
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Style

class OfflineMapsActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val seed =
            intent.getDoubleArrayExtra("area")?.let { a ->
                try {
                    OfflineMapArea(a[0], a[1], a[2], a[3])
                } catch (_: Exception) {
                    null
                }
            }
        setContent {
            ReceiverAppTheme {
                KeepScreenOnWhileLive()
                OfflineMapsContent(seed) { finish() }
            }
        }
    }
}

@Composable
private fun OfflineMapsContent(seed: OfflineMapArea?, close: () -> Unit) {
    val context = LocalContext.current
    val store = remember { OfflineMaps.get(context) }
    val state by store.state.collectAsState()
    val mode by store.mode.collectAsState()
    var name by rememberSaveable { mutableStateOf("My area") }
    var zoom by rememberSaveable { mutableFloatStateOf(10f) }
    var north by rememberSaveable { mutableDoubleStateOf(seed?.north ?: 65.0) }
    var east by rememberSaveable { mutableDoubleStateOf(seed?.east ?: 165.0) }
    var south by rememberSaveable { mutableDoubleStateOf(seed?.south ?: -65.0) }
    var west by rememberSaveable { mutableDoubleStateOf(seed?.west ?: -165.0) }
    var selected by remember { mutableStateOf<OfflineMapArea?>(null) }
    var deleting by remember { mutableStateOf<SavedMapArea?>(null) }
    var chosenArea by rememberSaveable { mutableStateOf(seed != null) }
    val initial = remember { OfflineMapArea(north, east, south, west) }
    var pickerFocus by remember { mutableStateOf(initial) }
    var focusRevision by remember { mutableIntStateOf(0) }
    val area = selected
    val estimate = area?.tileEstimate(zoom.toInt())
    val busy = state.active != null || state.creating
    LaunchedEffect(store) { store.refresh() }
    Surface(Modifier.fillMaxSize()) {
        Column(
            Modifier.safeDrawingPadding()
                .padding(horizontal = 16.dp)
                .verticalScroll(rememberScrollState())
        ) {
            Row {
                Text(
                    "Offline maps",
                    Modifier.weight(1f).padding(top = 12.dp),
                    style = MaterialTheme.typography.titleLarge,
                )
                TextButton(onClick = close) { Text("Done") }
            }
            MapOptions(null)
            Text(
                "Move and zoom the map to choose an area. Detail controls how far you can zoom offline.",
                style = MaterialTheme.typography.bodySmall,
            )
            OfflineAreaPicker(pickerFocus, focusRevision, chosenArea, mode, state.generation) {
                value ->
                selected = value
                value?.let {
                    north = it.north
                    east = it.east
                    south = it.south
                    west = it.west
                }
            }
            Text(
                "OpenFreeMap · © OpenMapTiles · © OpenStreetMap contributors",
                style = MaterialTheme.typography.labelSmall,
            )
            if (mode != BasemapMode.ONLINE)
                Text(
                    "Choose Online in the Map menu to browse new areas before downloading.",
                    style = MaterialTheme.typography.bodySmall,
                )
            OutlinedTextField(
                name,
                { name = it.take(80) },
                label = { Text("Area name") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
                enabled = !busy,
            )
            Text("Detail · zoom ${zoom.toInt()} (0–14)")
            Slider(zoom, { zoom = it }, valueRange = 0f..14f, steps = 13, enabled = !busy)
            Text(
                if (estimate == null) "Choose a smaller area on one side of the date line"
                else
                    "Up to $estimate tiles · rough estimate %.1f MB"
                        .format(Locale.US, estimate * 20_000 / 1e6),
                style = MaterialTheme.typography.bodySmall,
            )
            Text(
                "Maximum 3,000 tiles / 50 MB per area. Actual size varies; downloading stops at the limit.",
                style = MaterialTheme.typography.bodySmall,
            )
            if (estimate != null && estimate > OFFLINE_TILE_LIMIT)
                Text("Zoom in on the map or lower Detail.", color = MaterialTheme.colorScheme.error)
            Row {
                Button(
                    onClick = { area?.let { store.download(name, it, zoom.toInt()) } },
                    enabled =
                        !busy &&
                            !state.loading &&
                            name.isNotBlank() &&
                            estimate != null &&
                            estimate <= OFFLINE_TILE_LIMIT,
                ) {
                    Text("Download area")
                }
                if (busy) TextButton(onClick = store::cancel) { Text("Cancel download") }
            }
            if (state.loading || state.creating) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (state.message.isNotBlank())
                Text(state.message, style = MaterialTheme.typography.bodySmall)
            HorizontalDivider(Modifier.padding(vertical = 12.dp))
            Text(
                "Saved areas · %.1f MB".format(Locale.US, state.regions.sumOf { it.bytes } / 1e6),
                style = MaterialTheme.typography.titleMedium,
            )
            if (!state.loading && state.regions.isEmpty()) Text("No downloaded areas")
            state.regions.forEach { region ->
                Row(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
                    Column(Modifier.weight(1f)) {
                        Text(region.name, style = MaterialTheme.typography.titleSmall)
                        Text(
                            "${region.tiles} tiles · %.1f MB · zoom ${region.zoom}"
                                .format(Locale.US, region.bytes / 1e6),
                            style = MaterialTheme.typography.bodySmall,
                        )
                        Text(
                            if (region.complete) "Ready offline"
                            else if (state.active == region.id) "Downloading…"
                            else "Incomplete — delete and choose less detail or try again",
                            style = MaterialTheme.typography.bodySmall,
                        )
                        if (state.active == region.id)
                            LinearProgressIndicator(Modifier.fillMaxWidth())
                    }
                    if (region.complete)
                        TextButton(
                            onClick = {
                                chosenArea = true
                                pickerFocus = region.area
                                focusRevision++
                                store.setMode(BasemapMode.OFFLINE)
                            }
                        ) {
                            Text("View")
                        }
                    TextButton(onClick = { deleting = region }) { Text("Delete") }
                }
                HorizontalDivider()
            }
            Text(
                "Downloads are shared by all maps. They continue while Zare runs; interrupted downloads do not restart automatically. Map data is separate from settings backups.",
                Modifier.padding(vertical = 12.dp),
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
    deleting?.let { region ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text("Delete ${region.name}?") },
            text = { Text("Remove this downloaded area from all maps?") },
            confirmButton = {
                LiveImageLayerAnchor()
                TextButton(
                    onClick = {
                        deleting = null
                        store.delete(region.id)
                    }
                ) {
                    Text("Delete")
                }
            },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun OfflineAreaPicker(
    initial: OfflineMapArea,
    focusRevision: Int,
    explicitArea: Boolean,
    mode: BasemapMode,
    generation: Long,
    changed: (OfflineMapArea?) -> Unit,
) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val latestChanged by rememberUpdatedState(changed)
    val view = remember {
        ReceivedMaps.initialize(context)
        MapView(context).apply { onCreate(null) }
    }
    var map by remember { mutableStateOf<MapLibreMap?>(null) }
    val initialCamera = remember { MapInitialCamera() }
    var phoneStyle by remember { mutableStateOf<Style?>(null) }
    var currentStyleRevision by remember { mutableIntStateOf(0) }
    var fallback by remember { mutableStateOf(false) }
    DisposableEffect(view, owner) {
        var started = false
        var resumed = false
        var disposed = false
        fun sync() {
            val start = owner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
            val resume = owner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
            if (resumed && !resume) {
                view.onPause()
                resumed = false
            }
            if (started && !start) {
                view.onStop()
                started = false
            }
            if (!started && start) {
                view.onStart()
                started = true
            }
            if (!resumed && resume) {
                view.onResume()
                resumed = true
            }
        }
        val listener = LifecycleEventObserver { _, _ -> sync() }
        owner.lifecycle.addObserver(listener)
        sync()
        view.addOnDidFailLoadingMapListener { if (!disposed) fallback = true }
        view.getMapAsync { ready ->
            if (!disposed) {
                map = ready
                ready.addOnCameraIdleListener { latestChanged(visibleOfflineArea(ready)) }
            }
        }
        onDispose {
            disposed = true
            owner.lifecycle.removeObserver(listener)
            if (resumed) view.onPause()
            if (started) view.onStop()
            view.onDestroy()
            map = null
        }
    }
    LaunchedEffect(mode, generation) { fallback = false }
    LaunchedEffect(map, initial, focusRevision) {
        if (explicitArea) initialCamera.userMoved()
        map?.moveCamera(
            CameraUpdateFactory.newLatLngBounds(
                LatLngBounds.from(initial.north, initial.east, initial.south, initial.west),
                0,
            )
        )
    }
    LaunchedEffect(map, mode, generation, fallback) {
        phoneStyle = null
        val revision = ++currentStyleRevision
        map?.setStyle(
            if (mode == BasemapMode.NONE || fallback) Style.Builder().fromJson(EMPTY_STYLE)
            else Style.Builder().fromUri(BASEMAP_STYLE)
        ) {
            if (revision == currentStyleRevision && map != null) phoneStyle = it
        }
    }
    PhoneMapControl(map, phoneStyle, initialCamera, 9.0)
    if (fallback)
        Text(
            "Basemap unavailable. Use the Map menu to retry.",
            style = MaterialTheme.typography.bodySmall,
        )
    AndroidView(
        factory = {
            ExclusiveMapGestureFrame(it).apply {
                addView(view, android.widget.FrameLayout.LayoutParams(-1, -1))
            }
        },
        modifier = Modifier.fillMaxWidth().height(250.dp),
    )
}
