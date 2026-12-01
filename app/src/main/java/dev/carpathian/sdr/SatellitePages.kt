package dev.carpathian.sdr

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.carpathian.sdr.core.satellite.*
import java.time.Instant

@Composable
internal fun SatellitePassList(
    data: SatelliteData,
    passes: List<SatellitePass>?,
    busy: Boolean,
    forecastError: String,
    now: Instant,
    onMinimum: (Double) -> Unit,
    onCustom: () -> Unit,
    onSettings: () -> Unit,
    onSelect: (SatellitePass) -> Unit,
    leads: (SatelliteEntry, SatellitePass) -> List<Int>,
    onReminder: (SatelliteEntry, SatellitePass) -> Unit,
    onPoint: ((SatellitePass) -> Unit)? = null,
) {
    Column(Modifier.fillMaxSize()) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            listOf(0.0 to "All", 20.0 to "≥20°", 30.0 to "≥30°", 45.0 to "≥45°").forEach {
                (v, label) ->
                FilterChip(
                    data.minimumElevation == v,
                    { onMinimum(v) },
                    label = { Text(label) },
                    enabled = !busy,
                )
            }
            FilterChip(
                data.minimumElevation !in listOf(0.0, 20.0, 30.0, 45.0),
                onCustom,
                label = {
                    Text(
                        if (data.minimumElevation !in listOf(0.0, 20.0, 30.0, 45.0))
                            "Custom ${data.minimumElevation}°"
                        else "Custom"
                    )
                },
            )
        }
        Text("Next ${data.predictionHours} h", style = MaterialTheme.typography.bodySmall)
        if (data.observer == null)
            TextButton(onClick = onSettings) { Text("Set observer in Settings") }
        if (passes == null && data.observer != null)
            LinearProgressIndicator(Modifier.fillMaxWidth())
        if (passes?.isEmpty() == true) Text("No passes meet the elevation filters in this window.")
        if (forecastError.isNotBlank()) Text(forecastError, color = MaterialTheme.colorScheme.error)
        LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(passes.orEmpty(), key = { it.identity }) { pass ->
                val e =
                    data.entries.firstOrNull { it.catalogNumber == pass.catalogNumber }
                        ?: return@items
                OutlinedCard(onClick = { onSelect(pass) }) {
                    Column(Modifier.padding(12.dp)) {
                        Row {
                            Text(
                                e.name,
                                Modifier.weight(1f),
                                style = MaterialTheme.typography.titleMedium,
                            )
                            PassBell(leads(e, pass).size, pass.horizonRise != null) {
                                onReminder(e, pass)
                            }
                        }
                        Text(
                            if (pass.continuouslyVisible) "Continuously visible"
                            else if (pass.ongoing) "Ongoing · LOS ${satelliteTime(pass.horizonSet)}"
                            else "AOS ${satelliteTime(pass.horizonRise)}"
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            SatellitePassBadge(pass.maximum.elevationDeg)
                            Text(
                                "Max %.0f°".format(pass.maximum.elevationDeg),
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                        onPoint?.let { point -> PointAntennaAction { point(pass) } }
                        e.minimumElevation?.let {
                            Text("Min $it°", style = MaterialTheme.typography.bodySmall)
                        }
                        e.orbit?.tuningIssue(now)?.let {
                            Text(
                                it,
                                color = MaterialTheme.colorScheme.error,
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun SatelliteCatalogue(
    data: SatelliteData,
    now: Instant,
    onSelect: (SatelliteEntry) -> Unit,
) {
    LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        items(data.entries, key = { it.catalogNumber }) { e ->
            OutlinedCard(onClick = { onSelect(e) }) {
                Column(Modifier.padding(12.dp)) {
                    Text(
                        "${e.name} · ${e.catalogNumber}",
                        style = MaterialTheme.typography.titleMedium,
                    )
                    Text(
                        e.orbit?.let {
                            "Orbit age ${java.time.Duration.between(Instant.parse(it.epochUtc),now).toHours()} h"
                        } ?: "No cached orbital elements"
                    )
                    if (e.notificationMinutes.orEmpty().isNotEmpty())
                        Text(
                            "Alerts: ${e.notificationMinutes.orEmpty().joinToString {leadLabel(it)}}",
                            style = MaterialTheme.typography.bodySmall,
                        )
                }
            }
        }
    }
}

@Composable
internal fun SatelliteDetail(
    data: SatelliteData,
    entry: SatelliteEntry?,
    now: Instant,
    busy: Boolean,
    downloadsBlocked: Boolean,
    nextUpdate: Long,
    onRefresh: () -> Unit,
    onMinimum: (SatelliteEntry) -> Unit,
    onReminder: (SatelliteEntry) -> Unit,
    onProfile: (SatelliteProfile) -> Unit,
    onNewProfile: () -> Unit,
    onLive: () -> Unit,
    onRemove: (SatelliteEntry) -> Unit,
) {
    Column(
        Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (entry == null) Text("Add or import a satellite using +")
        else {
            Text(
                "${entry.name} · ${entry.catalogNumber}",
                style = MaterialTheme.typography.titleLarge,
            )
            Text(
                entry.orbit?.let {
                    "Epoch ${it.epochUtc}\nRetrieved ${it.retrievedUtc}\n${it.source}"
                } ?: "No cached orbit"
            )
            entry.orbit?.tuningIssue(now)?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            TextButton(
                enabled = !busy && !downloadsBlocked && now.toEpochMilli() >= nextUpdate,
                onClick = onRefresh,
            ) {
                Text("Update orbit")
            }
            if (nextUpdate > now.toEpochMilli())
                Text("Next allowed ${satelliteTime(Instant.ofEpochMilli(nextUpdate))}")
            TextButton(onClick = { onMinimum(entry) }) {
                Text(
                    "Minimum elevation: ${entry.minimumElevation?.let {"$it° (override)"} ?: "Global ${data.minimumElevation}°"}"
                )
            }
            TextButton(onClick = { onReminder(entry) }) {
                Text(
                    "Default pass alerts: ${entry.notificationMinutes.orEmpty().takeIf {it.isNotEmpty()}?.joinToString {leadLabel(it)} ?: "Off"}"
                )
            }
            Text("Receive profiles", style = MaterialTheme.typography.titleMedium)
            entry.profiles.forEach { p ->
                OutlinedCard(onClick = { onProfile(p) }) {
                    Column(Modifier.padding(12.dp)) {
                        Text(p.label)
                        Text(
                            "${satelliteFrequency(p.downlinkHz)} · ${p.mode} · ${p.decoder ?: "Tune only"}"
                        )
                        if (p.notes.isNotBlank())
                            Text(p.notes, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
            TextButton(onClick = onNewProfile) { Text("Add profile") }
            TextButton(onClick = onLive) { Text("Open Live") }
            TextButton(enabled = !busy, onClick = { onRemove(entry) }) {
                Text("Remove from catalog", color = MaterialTheme.colorScheme.error)
            }
        }
    }
}
