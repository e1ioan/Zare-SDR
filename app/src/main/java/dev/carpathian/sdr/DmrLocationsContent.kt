package dev.carpathian.sdr

import android.content.ClipData
import android.content.ClipboardManager
import android.content.res.Configuration
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import dev.carpathian.sdr.core.decoders.*
import dev.carpathian.sdr.core.decoders.voice.*
import java.util.Locale

internal fun dmrReportMapFocus(report: DmrPacketReport, request: Int = 0): ReceivedMapFocus? =
    report.position?.let {
        ReceivedMapFocus(
            "${report.identity}:${report.event.last.sample}:${report.event.last.third}",
            report.stationName ?: "DMR ${report.event.radio}",
            it,
            request,
        )
    }

internal fun dmrSameStation(a: VoiceDataEvent, b: VoiceDataEvent): Boolean =
    a.source == b.source &&
        a.radio == b.radio &&
        a.color == b.color &&
        a.slot == b.slot &&
        a.revision == b.revision &&
        a.nativeGeneration == b.nativeGeneration &&
        a.inputGeneration == b.inputGeneration

internal fun dmrLocationSummary(report: DmrPacketReport): String =
    report.position?.let { String.format(Locale.US, "%.6f, %.6f", it.latitude, it.longitude) }
        ?: "No valid fix"

internal fun dmrLocationDetails(report: DmrPacketReport): String = buildString {
    val e = report.event
    val location = requireNotNull(e.location)
    appendLine(dmrLocationSummary(report))
    appendLine(dmrMessageMetadata(e))
    appendLine("${e.source.channelHz} Hz · ${location.coordinateFormat.name} · radio-reported")
    location.speedMetresPerSecond?.let {
        appendLine("Speed: ${String.format(Locale.US, "%.2f", it)} m/s")
    }
    location.courseDegrees?.let {
        appendLine("Course: ${String.format(Locale.US, "%.1f", it)}° true")
    }
    location.reportedTime?.let {
        appendLine(
            String.format(
                Locale.US,
                "GNSS: %02d-%02d-YY%02d %02d:%02d:%02d.%09d (century not supplied)",
                it.day,
                it.month,
                it.yearTwoDigits,
                it.hour,
                it.minute,
                it.second,
                it.nanos,
            )
        )
    }
    appendLine(
        "Reception source time: " +
            (e.source.clock.utcMillis(e.last.sample)?.let {
                java.time.Instant.ofEpochMilli(it).toString()
            } ?: "unknown")
    )
    appendLine("Source ${e.source.clock.sourceId} · segment ${e.source.clock.segmentId}")
    appendLine(
        "Observed IQ ${e.first.sample}+${e.first.third}/3 → ${e.last.sample}+${e.last.third}/3"
    )
    append(
        if (location.nmeaChecksumValid) "Integrity: header / packet CRC and NMEA checksum verified"
        else if (location.coordinateFormat != VoiceCoordinateFormat.NMEA_RMC)
            "Integrity: header / packet CRC verified"
        else if (!location.nmeaChecksumPresent)
            "Integrity: header / packet CRC verified; NMEA checksum ABSENT"
        else "Integrity: header / packet CRC verified; NMEA checksum INVALID"
    )
    location.formatNotes.forEach {
        appendLine()
        append(it)
    }
}

@Composable
internal fun DmrLocationDetails(
    report: DmrPacketReport,
    fullscreen: Boolean,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val text = dmrLocationDetails(report)
    ReceiverPanel("DMR location", fullscreen, onDismiss) {
        TextButton(
            onClick = {
                context
                    .getSystemService(ClipboardManager::class.java)
                    .setPrimaryClip(ClipData.newPlainText("DMR location", text))
            }
        ) {
            Text("Copy")
        }
        SelectionContainer { Text(text) }
    }
}

@Composable
internal fun DmrLocationRow(
    report: DmrPacketReport,
    onDetails: () -> Unit,
    onMap: (DmrPacketReport) -> Unit,
) {
    CollectionRow(
        title = report.stationName ?: "DMR ${report.event.radio}",
        subtitle =
            dmrLocationSummary(report) +
                if (report.event.location?.nmeaChecksumValid == false) " · NMEA checksum invalid"
                else "",
        meta = dmrMessageMetadata(report.event),
        onClick = onDetails,
    ) { dismiss ->
        DropdownMenuItem(
            text = { Text("Details") },
            onClick = {
                dismiss()
                onDetails()
            },
        )
        DropdownMenuItem(
            text = { Text("Show on map") },
            enabled = report.position != null,
            onClick = {
                dismiss()
                onMap(report)
            },
        )
    }
}

@Composable
internal fun DmrLocationsContent(
    history: DmrMessageSnapshot,
    fullscreen: Boolean,
    onMap: (DmrPacketReport?) -> Unit,
    modifier: Modifier = Modifier,
) {
    var detail by remember { mutableStateOf<DmrPacketReport?>(null) }
    Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(
                "Last 100 reports · this session",
                Modifier.weight(1f),
                style = MaterialTheme.typography.bodySmall,
            )
            TextButton(onClick = { onMap(null) }, enabled = history.targets.isNotEmpty()) {
                Text("Map")
            }
        }
        if (history.locations.isEmpty()) Text("No location reports yet.")
        LazyColumn(Modifier.weight(1f).fillMaxWidth()) {
            items(history.locations, key = { it.event.sequence }) { report ->
                DmrLocationRow(report, { detail = report }, { onMap(it) })
            }
        }
    }
    detail?.let { DmrLocationDetails(it, fullscreen) { detail = null } }
}

@Composable
internal fun DmrMapPanel(
    targets: List<ReceivedTarget>,
    initialReport: DmrPacketReport?,
    fullscreen: Boolean,
    onDismiss: () -> Unit,
) {
    val landscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    var focus by remember { mutableStateOf(initialReport?.let { dmrReportMapFocus(it) }) }
    var focusedReport by remember { mutableStateOf(initialReport) }
    var detail by remember { mutableStateOf<DmrPacketReport?>(null) }
    ReceiverPanel("DMR map", fullscreen, onDismiss, scrollable = false, fullWindow = true) {
        val mapContent: @Composable (Modifier) -> Unit = { modifier ->
            ReceivedTargetMap(targets, modifier, focus) { id ->
                detail =
                    if (id == focus?.id) focusedReport
                    else targets.firstOrNull { it.id == id }?.lastReport as? DmrPacketReport
            }
        }
        val controls: @Composable (Modifier) -> Unit = { modifier ->
            Column(
                modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    "${targets.size} stations · session history",
                    style = MaterialTheme.typography.bodySmall,
                )
                TextButton(
                    onClick = {
                        focus = null
                        focusedReport = null
                    }
                ) {
                    Text("Clear selection")
                }
                focusedReport?.let { report ->
                    Text("DMR ${report.event.radio}")
                    Text(dmrLocationSummary(report))
                    TextButton(
                        onClick = { focus = focus?.copy(request = (focus?.request ?: 0) + 1) }
                    ) {
                        Text("Center")
                    }
                    TextButton(onClick = { detail = report }) { Text("Details") }
                }
                if (focusedReport == null)
                    Text("Tap a station for details.", style = MaterialTheme.typography.bodySmall)
            }
        }
        if (landscape)
            Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                mapContent(Modifier.weight(1.5f).fillMaxHeight())
                controls(Modifier.weight(1f).fillMaxHeight())
            }
        else
            Column(Modifier.fillMaxSize()) {
                mapContent(Modifier.weight(1f).fillMaxWidth())
                controls(Modifier.fillMaxWidth().heightIn(max = 180.dp))
            }
    }
    detail?.let { DmrLocationDetails(it, fullscreen) { detail = null } }
}
