package dev.carpathian.sdr

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import dev.carpathian.sdr.core.satellite.SatelliteEntry
import dev.carpathian.sdr.core.satellite.SatelliteProfile

/** Browsing receive profiles never tunes; both Tune actions consume the selected profile. */
@Composable
internal fun SatelliteFrequencyChooser(
    entry: SatelliteEntry,
    selected: SatelliteProfile?,
    onSelect: (SatelliteProfile) -> Unit,
) {
    var expanded by remember(entry.catalogNumber) { mutableStateOf(false) }
    if (entry.profiles.isEmpty()) {
        Text("No receive frequencies saved. Add a receive profile in satellite details.")
        return
    }
    Box {
        OutlinedButton(
            onClick = { expanded = true },
            modifier =
                Modifier.fillMaxWidth().semantics {
                    contentDescription = "Satellite receive frequency"
                },
        ) {
            Text(
                selected?.let { "${satelliteFrequency(it.downlinkHz)} · ${it.label} ▾" }
                    ?: "Choose frequency ▾"
            )
        }
        DropdownMenu(expanded, { expanded = false }) {
            entry.profiles.forEach { p ->
                DropdownMenuItem(
                    text = {
                        Text(
                            "${satelliteFrequency(p.downlinkHz)} · ${p.label} · ${p.decoder ?: "Voice"}${if (selected?.id == p.id) " ✓" else ""}"
                        )
                    },
                    onClick = {
                        expanded = false
                        onSelect(p)
                    },
                )
            }
        }
    }
}
