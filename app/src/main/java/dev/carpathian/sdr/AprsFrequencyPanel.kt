package dev.carpathian.sdr

import android.content.Context
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.edit
import dev.carpathian.sdr.core.FrequencyInput
import java.util.Locale

internal object AprsFrequency {
    const val EUROPE_HZ = 144_800_000L
    const val NORTH_AMERICA_HZ = 144_390_000L

    fun parse(text: String): Long = FrequencyInput.parseMhz(text, FrequencyInput.RADIO_RANGE_HZ)
}

/** Explicit profile selection only. Enabling APRS by itself keeps the current frequency. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun AprsFrequencyPanel(
    fullscreen: Boolean,
    currentHz: Long,
    onDismiss: () -> Unit,
    onTune: (Long) -> Unit,
) {
    val prefs = LocalContext.current.getSharedPreferences("radio", Context.MODE_PRIVATE)
    var text by rememberSaveable {
        mutableStateOf(
            "%.6f"
                .format(
                    Locale.US,
                    prefs
                        .getLong("aprsFrequencyHzV1", AprsFrequency.EUROPE_HZ)
                        .takeIf { it in FrequencyInput.RADIO_RANGE_HZ }
                        .let { it ?: AprsFrequency.EUROPE_HZ } / 1e6,
                )
        )
    }
    var error by rememberSaveable { mutableStateOf<String?>(null) }
    fun choose(hz: Long) {
        text = "%.6f".format(Locale.US, hz / 1e6)
        error = null
    }
    fun tune(hz: Long) {
        // Remember the operator's requested profile, not a hardware readback or region guess.
        prefs.edit { putLong("aprsFrequencyHzV1", hz) }
        onTune(hz)
    }
    ReceiverPanel("Tune APRS", fullscreen, onDismiss) {
        Text("Choose a common frequency or enter the frequency used locally. NFM / 1200 baud.")
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(onClick = { choose(AprsFrequency.EUROPE_HZ) }) { Text("Europe · 144.800") }
            TextButton(onClick = { choose(AprsFrequency.NORTH_AMERICA_HZ) }) {
                Text("North America · 144.390")
            }
        }
        OutlinedTextField(
            value = text,
            onValueChange = {
                text = it
                error = null
            },
            label = { Text("APRS frequency · MHz") },
            singleLine = true,
            isError = error != null,
            modifier = Modifier.fillMaxWidth(),
        )
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        Text("The selected receiver's actual frequency/rate capabilities still apply.")
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = {
                    runCatching { AprsFrequency.parse(text) }
                        .onSuccess { tune(it) }
                        .onFailure { error = it.message }
                }
            ) {
                Text("Tune and enable APRS")
            }
        }
        TextButton(onClick = { tune(currentHz) }) {
            Text("Use current · %.6f MHz".format(Locale.US, currentHz / 1e6))
        }
    }
}
