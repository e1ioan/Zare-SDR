package dev.carpathian.sdr

import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@Composable
private fun aircraftRepository(): AircraftOnlineRepository {
    val app = LocalContext.current.applicationContext
    return remember(app) { AircraftOnlineRepository.get(app) }
}

@Composable
internal fun AircraftOnlineMenuItem(onDismiss: () -> Unit) {
    val repository = aircraftRepository()
    val settings by repository.settings.collectAsStateWithLifecycle()
    DropdownMenuItem(
        text = { Text("Online aircraft info") },
        trailingIcon = { Switch(settings.enabled, onCheckedChange = null) },
        onClick = {
            repository.setEnabled(!settings.enabled)
            onDismiss()
        },
    )
}

/** Only selected-aircraft UI invokes lookup; packet lists and DSP never do. */
@Composable
internal fun AircraftOnlineSummary(icao: String, onDetails: () -> Unit) {
    val repository = aircraftRepository()
    val settings by repository.settings.collectAsStateWithLifecycle()
    key(icao, settings.generation) {
        var result by remember { mutableStateOf<AircraftLookup?>(null) }
        LaunchedEffect(icao, settings.enabled) {
            if (settings.enabled) result = repository.lookup(icao)
        }
        val info = (result as? AircraftLookup.Found)?.info
        TextButton(onClick = onDetails) {
            Text(
                info
                    ?.let {
                        listOfNotNull(it.registration, it.manufacturer, it.type).joinToString(" · ")
                    }
                    ?.takeIf { it.isNotBlank() }
                    ?.let { "$it · Aircraft info" } ?: "Aircraft info",
                maxLines = 2,
            )
        }
    }
}

@Composable
internal fun AircraftOnlineCard(icao: String) {
    val repository = aircraftRepository()
    val settings by repository.settings.collectAsStateWithLifecycle()
    HorizontalDivider()
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(
            "Online aircraft info",
            Modifier.weight(1f),
            style = MaterialTheme.typography.titleMedium,
        )
        Switch(
            settings.enabled,
            onCheckedChange = repository::setEnabled,
            modifier = Modifier.semantics { contentDescription = "Online aircraft info" },
        )
    }
    if (!settings.enabled) {
        Text(
            "Look up this aircraft with adsbdb and Airport-Data. The selected aircraft ID is shared with these services.",
            style = MaterialTheme.typography.bodySmall,
        )
    } else key(icao, settings.generation) { AircraftOnlineContent(icao, repository) }
    HorizontalDivider()
}

@Composable
private fun AircraftOnlineContent(icao: String, repository: AircraftOnlineRepository) {
    var attempt by remember { mutableIntStateOf(0) }
    var result by remember { mutableStateOf<AircraftLookup?>(null) }
    val uri = LocalUriHandler.current
    LaunchedEffect(icao, attempt) {
        result = null
        result = repository.lookup(icao, refresh = attempt > 0)
    }
    when (val state = result) {
        null -> LinearProgressIndicator(Modifier.fillMaxWidth())
        AircraftLookup.Disabled -> Unit
        AircraftLookup.NotFound -> Text("No additional aircraft details found.")
        is AircraftLookup.Unavailable -> {
            Text(state.message, style = MaterialTheme.typography.bodySmall)
            TextButton(onClick = { attempt++ }) { Text("Retry") }
        }
        is AircraftLookup.Found -> {
            val info = state.info
            val model = listOfNotNull(info.manufacturer, info.type).distinct().joinToString(" ")
            if (model.isNotBlank()) Text(model, style = MaterialTheme.typography.titleMedium)
            val identity = listOfNotNull(info.registration, info.typeCode).joinToString(" · ")
            if (identity.isNotBlank()) Text(identity)
            info.registeredOwner?.let { Text("Registered owner: $it") }
            info.country?.let { Text("Owner country: $it") }
            TextButton(onClick = { runCatching { uri.openUri("https://www.adsbdb.com/") } }) {
                Text(
                    "Aircraft data: adsbdb · PlaneBase",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            AircraftOnlinePhoto(info, repository)
        }
    }
}

@Composable
private fun AircraftOnlinePhoto(info: AircraftOnlineInfo, repository: AircraftOnlineRepository) {
    var photo by remember(info) { mutableStateOf<AircraftOnlinePhoto?>(null) }
    var loading by remember(info) { mutableStateOf(true) }
    var attempt by remember(info) { mutableIntStateOf(0) }
    val uri = LocalUriHandler.current
    LaunchedEffect(info, attempt) {
        loading = true
        photo = repository.photo(info, refresh = attempt > 0)
        loading = false
    }
    val current = photo
    if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
    else if (current == null) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Photo unavailable", style = MaterialTheme.typography.bodySmall)
            TextButton(onClick = { attempt++ }) { Text("Retry photo") }
        }
    } else {
        Image(
            current.bitmap.asImageBitmap(),
            "Photo of ${info.registration ?: info.icao}",
            Modifier.fillMaxWidth().height(180.dp).clickable(onClickLabel = "View original photo") {
                runCatching { uri.openUri(current.link.original.toString()) }
            },
            contentScale = ContentScale.Fit,
        )
        TextButton(onClick = { runCatching { uri.openUri(current.link.original.toString()) } }) {
            Text(
                "© ${current.link.photographer} · Airport-Data · View original",
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}
