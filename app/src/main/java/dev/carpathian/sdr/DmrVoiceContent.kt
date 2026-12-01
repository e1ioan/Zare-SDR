package dev.carpathian.sdr

import android.content.res.Configuration
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.carpathian.sdr.core.decoders.voice.*
import java.text.DateFormat
import java.util.Date

internal fun dmrCallDetails(record: DmrCallRecord): String = buildString {
    appendLine(dmrDestinationLabel(record.call))
    appendLine("Source radio: ${record.call.radio ?: "unknown"}")
    appendLine("${dmrCallSlotLabel(record.call)} · CC ${record.call.color ?: "unknown"}")
    appendLine(dmrProtectionLabel(record.call))
    record.call.algorithm
        ?.takeUnless { record.call.bpKeyApplied }
        ?.let {
            appendLine(
                "Algorithm: ${VoiceKeySpec.label(it)} · key ID ${record.call.keyId ?: "unknown"}"
            )
        }
    appendLine(
        "Received on this device: ${DateFormat.getDateTimeInstance().format(Date(record.receivedAtMillis))}"
    )
    appendLine(
        "Source UTC: ${record.sourceUtcMillis?.let { java.time.Instant.ofEpochMilli(it).toString() } ?: "unknown"}"
    )
    appendLine("Channel: ${record.identity.source.channelHz} Hz")
    appendLine(
        "Input: ${record.identity.source.clock.sourceId} / ${record.identity.source.clock.segmentId}"
    )
    appendLine("Activity: ${record.identity.activity} · revision ${record.identity.revision}")
    appendLine(
        "Start observation: ${record.start?.let { "${it.sample}+${it.third}/3" } ?: "not retained"}"
    )
    appendLine(
        "Last observation: ${record.latest.sample}+${record.latest.third}/3 at ${record.identity.source.clock.sampleRate} complex samples/s"
    )
    appendLine(
        "End: ${record.end?.reason?.name?.lowercase()?.replace('_', ' ') ?: if (record.active) "no end event" else "end event unavailable"}"
    )
    if (record.incomplete) appendLine("Journal incomplete; unknown boundaries are not inferred.")
}

@Composable
internal fun DmrVoiceContent(
    state: VoiceSnapshot,
    timeline: DmrCallTimelineSnapshot,
    fullscreen: Boolean,
    modifier: Modifier,
    onSettings: () -> Unit,
    controls: @Composable () -> Unit = {},
    results: (@Composable (Modifier) -> Unit)? = null,
) {
    var detailId by rememberSaveable { mutableStateOf<String?>(null) }
    val current = timeline.calls.firstOrNull { it.isCurrent(state) }
    val shown = current ?: timeline.calls.firstOrNull()
    val landscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    val historyScroll = rememberLazyListState()
    val summaryScroll = rememberScrollState()
    fun LazyListScope.historyRows() {
        items(timeline.calls, key = { it.identity.toString() }) { record ->
            CallHistoryRow(record, active = record.isCurrent(state)) {
                detailId = record.identity.toString()
            }
        }
    }
    if (landscape) {
        Row(modifier, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Column(
                Modifier.weight(1f).fillMaxHeight().verticalScroll(summaryScroll),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                CurrentCallCard(shown, current != null) { detailId = shown?.identity?.toString() }
                controls()
                CallFilters(state, onSettings)
            }
            VerticalDivider(Modifier.fillMaxHeight())
            if (results != null) results(Modifier.weight(1f).fillMaxHeight())
            else
                LazyColumn(
                    Modifier.weight(1f).fillMaxHeight(),
                    state = historyScroll,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    item(key = "history-heading") { CallHistoryHeading() }
                    if (timeline.calls.isEmpty())
                        item {
                            Text(
                                "No call history yet",
                                Modifier.padding(12.dp),
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                    historyRows()
                }
        }
    } else {
        LazyColumn(
            modifier,
            state = historyScroll,
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            item(key = "current-call") {
                CurrentCallCard(shown, current != null) { detailId = shown?.identity?.toString() }
            }
            item(key = "call-controls") {
                CallFilters(state, onSettings)
                CallHistoryHeading()
            }
            historyRows()
        }
    }
    timeline.calls
        .firstOrNull { it.identity.toString() == detailId }
        ?.let { record ->
            ReceiverPanel("Call details", fullscreen, onDismiss = { detailId = null }) {
                SelectionContainer { Text(dmrCallDetails(record)) }
            }
        }
}

@Composable
private fun CurrentCallCard(shown: DmrCallRecord?, active: Boolean, onDetails: () -> Unit) {
    if (shown == null) {
        Row(
            Modifier.fillMaxWidth().padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            DmrActivityIcon(false, "No active call")
            Text("No calls yet", style = MaterialTheme.typography.titleMedium)
        }
    } else
        Card(
            onClick = onDetails,
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = receiverSurface(Color(0xFF203443))),
        ) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        if (active) "Current call" else "Last call",
                        Modifier.weight(1f),
                        style = MaterialTheme.typography.titleMedium,
                    )
                    DmrActivityIcon(active, if (active) "Call active" else "Call inactive")
                }
                Text(
                    dmrDestinationLabel(shown.call),
                    style = MaterialTheme.typography.headlineMedium,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(24.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    CallField("Source", shown.call.radio?.toString() ?: "Unknown")
                    CallField("Privacy", dmrProtectionLabel(shown.call))
                }
                CallTimestamp(shown)
            }
        }
}

@Composable
private fun CallFilters(state: VoiceSnapshot, onSettings: () -> Unit) {
    TextButton(onClick = onSettings) {
        Text(
            "Filters · ${if (state.options.slot == 0) "Auto slot" else "Slot ${state.options.slot}"} · CC ${state.options.color.takeIf { it >= 0 } ?: "All"} · ${if (state.options.target == 0L) "All destinations" else "ID ${state.options.target}"} ▾"
        )
    }
    val warnings = buildList {
        if (state.options.ignorePrivacyMute) add("Privacy mute bypassed")
        if (state.slots.any { it.inputKind == VoiceInputKind.MOBILE } && state.options.slot != 0)
            add("Handheld requires Auto slot")
    }
    if (warnings.isNotEmpty())
        Text(
            warnings.joinToString(" · "),
            Modifier.fillMaxWidth().clickable(onClick = onSettings).padding(horizontal = 8.dp),
            fontSize = 11.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            color = MaterialTheme.colorScheme.error,
        )
}

@Composable
private fun CallHistoryHeading() {
    Text(
        "Call history",
        Modifier.padding(horizontal = 8.dp, vertical = 8.dp),
        style = MaterialTheme.typography.titleMedium,
    )
}

@Composable
private fun CallField(label: String, value: String) {
    Column {
        Text(
            label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(value, style = MaterialTheme.typography.bodyLarge)
    }
}

@Composable
private fun CallTimestamp(record: DmrCallRecord) {
    val stamp =
        remember(record.displayMillis) {
            DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.MEDIUM)
                .format(Date(record.displayMillis))
        }
    Text(
        stamp + if (record.sourceUtcMillis != null) " · source time" else " · received",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun CallHistoryRow(record: DmrCallRecord, active: Boolean, onClick: () -> Unit) {
    Surface(
        Modifier.fillMaxWidth().clickable(onClick = onClick),
        color = MaterialTheme.colorScheme.surface,
    ) {
        Column(
            Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    dmrDestinationLabel(record.call),
                    Modifier.weight(1f),
                    style = MaterialTheme.typography.titleMedium,
                )
                DmrActivityIcon(active, if (active) "Call active" else "Call inactive")
            }
            CallTimestamp(record)
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(20.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    "Source ${record.call.radio ?: "unknown"}",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Text(
                    dmrProtectionLabel(record.call),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
        }
    }
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
}

internal fun dmrCallsCsv(snapshot: DmrCallTimelineSnapshot): String = buildString {
    appendLine(
        "slot,input,radio,destination,color,group,call,revision,privacy,decrypted,key_id,algorithm,received_at_ms,source_utc_ms,frequency_hz,source,segment,activity,active,end_reason,bp_key_applied,no_algorithm_header"
    )
    snapshot.calls.forEach { record ->
        val call = record.call
        val values =
            listOf(
                call.slot.takeIf { call.slotKnown },
                call.inputKind.name.lowercase(),
                call.radio,
                call.destination,
                call.color,
                call.group,
                call.callId.takeIf { it > 0 },
                call.revision,
                call.privacy.name.lowercase(),
                call.decrypted && !call.bpKeyApplied,
                call.keyId,
                call.algorithm.takeUnless { call.bpKeyApplied },
                record.receivedAtMillis,
                record.sourceUtcMillis,
                record.identity.source.channelHz,
                record.identity.source.clock.sourceId,
                record.identity.source.clock.segmentId,
                record.identity.activity,
                record.active,
                record.end?.reason?.name?.lowercase(),
                call.bpKeyApplied,
                call.noAlgorithmHeader,
            )
        appendLine(
            values.joinToString(",") { value ->
                "\"" + (value?.toString() ?: "").replace("\"", "\"\"") + "\""
            }
        )
    }
}
