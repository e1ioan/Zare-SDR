package dev.carpathian.sdr

import android.content.Context
import android.content.Intent
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import org.maplibre.android.geometry.LatLngBounds
import org.maplibre.android.maps.MapLibreMap

internal fun visibleOfflineArea(map: MapLibreMap?): OfflineMapArea? =
    try {
        map?.projection?.visibleRegion?.latLngBounds?.let { b ->
            OfflineMapArea(
                b.latitudeNorth.coerceAtMost(85.05112878),
                b.longitudeEast,
                b.latitudeSouth.coerceAtLeast(-85.05112878),
                b.longitudeWest,
            )
        }
    } catch (_: IllegalArgumentException) {
        null
    }

internal fun openOfflineMaps(context: Context, area: OfflineMapArea? = null) {
    context.startActivity(
        Intent(context, OfflineMapsActivity::class.java).apply {
            area?.let { putExtra("area", doubleArrayOf(it.north, it.east, it.south, it.west)) }
        }
    )
}

@Composable
internal fun MapOptions(map: MapLibreMap?) {
    val context = LocalContext.current
    val store = remember { OfflineMaps.get(context) }
    val mode by store.mode.collectAsState()
    var expanded by remember { mutableStateOf(false) }
    Box {
        TextButton(onClick = { expanded = true }) { Text("Map · ${mode.label} ▾") }
        DropdownMenu(expanded, { expanded = false }) {
            BasemapMode.entries.forEach { value ->
                DropdownMenuItem(
                    text = { Text(if (value == mode) "✓ ${value.label}" else value.label) },
                    onClick = {
                        store.setMode(value)
                        expanded = false
                    },
                )
            }
            HorizontalDivider()
            DropdownMenuItem(
                text = { Text("Download this area") },
                enabled = map != null,
                onClick = {
                    expanded = false
                    val area = visibleOfflineArea(map)
                    if (area != null) openOfflineMaps(context, area)
                    else
                        android.widget.Toast.makeText(
                                context,
                                "Zoom in or choose an area on one side of the date line",
                                android.widget.Toast.LENGTH_LONG,
                            )
                            .show()
                },
            )
            DropdownMenuItem(
                text = { Text("Offline maps") },
                onClick = {
                    expanded = false
                    openOfflineMaps(context)
                },
            )
        }
    }
}
