package dev.carpathian.sdr

import android.content.SharedPreferences
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.edit
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal class ImageStoragePreferences(private val prefs: SharedPreferences) {
    // Retain the old key and its custom values: older backups migrate without losing the limit.
    fun budgetMiB(): Int = (prefs.all[KEY] as? Int ?: 2048).coerceIn(256, 32768)

    fun selectGiB(gib: Int) {
        require(gib in CHOICES_GIB)
        prefs.edit { putInt(KEY, gib * 1024) }
    }

    companion object {
        const val KEY = "balloonStorageMiB"
        val CHOICES_GIB = listOf(1, 2, 4, 8)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ImageStorageSettings() {
    val context = LocalContext.current
    val prefs = remember(context) { context.getSharedPreferences("radio", 0) }
    val preferences = remember(prefs) { ImageStoragePreferences(prefs) }
    var budget by remember(preferences) { mutableIntStateOf(preferences.budgetMiB()) }
    DisposableEffect(prefs) {
        val listener =
            SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
                if (key == null || key == ImageStoragePreferences.KEY)
                    budget = preferences.budgetMiB()
            }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        budget = preferences.budgetMiB()
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    val store = remember(context) { DecodedStore.get(context) }
    val items by store.items.collectAsStateWithLifecycle()
    var refresh by remember { mutableIntStateOf(0) }
    val storage by
        produceState<Result<DecodedImageStorage>?>(null, items, budget, refresh) {
            value = withContext(Dispatchers.IO) { runCatching { store.imageStorage() } }
        }
    Text("Decoded images", style = MaterialTheme.typography.titleSmall)
    Text("Shared limit for SSTV and SSDV images, including Image Trash.")
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        ImageStoragePreferences.CHOICES_GIB.forEach { gib ->
            FilterChip(
                selected = budget == gib * 1024,
                onClick = { preferences.selectGiB(gib) },
                label = { Text("$gib GiB") },
                modifier = Modifier.heightIn(min = 48.dp),
            )
        }
    }
    if (budget !in ImageStoragePreferences.CHOICES_GIB.map { it * 1024 })
        Text("Current custom limit: $budget MiB (preserved)")
    storage?.fold(
        onSuccess = {
            Text(
                "Used: ${it.used / (1024 * 1024)} MiB · Available on device: ${it.free / (1024 * 1024)} MiB"
            )
            if (it.warning.isNotBlank()) Text(it.warning, color = MaterialTheme.colorScheme.error)
        },
        onFailure = {
            Text(
                "Cannot read image storage: ${it.message}",
                color = MaterialTheme.colorScheme.error,
            )
        },
    ) ?: Text("Reading image storage…")
    Text(
        "Keeps 256 MiB free on the device. Lowering the limit never deletes images. New saves pause or fail visibly when full; permanently delete unwanted images from Image Trash to free space."
    )
    Text(
        "This limit does not cover WAV recordings, IQ files or offline maps.",
        style = MaterialTheme.typography.bodySmall,
    )
    TextButton(onClick = { refresh++ }) { Text("Refresh storage") }
}
