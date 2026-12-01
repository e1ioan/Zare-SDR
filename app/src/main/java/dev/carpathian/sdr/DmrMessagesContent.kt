package dev.carpathian.sdr

import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import dev.carpathian.sdr.core.decoders.voice.DmrPacketReport
import dev.carpathian.sdr.core.decoders.voice.VoiceDataEvent

@Composable
internal fun DmrMessagesContent(
    history: DmrMessageSnapshot,
    stations: Boolean,
    fullscreen: Boolean,
    onDelete: (Long) -> Unit,
    modifier: Modifier = Modifier,
    onMap: (DmrPacketReport) -> Unit = {},
) {
    var locationDetail by remember { mutableStateOf<DmrPacketReport?>(null) }
    val context = LocalContext.current
    var detail by remember { mutableStateOf<VoiceDataEvent?>(null) }
    fun copy(e: VoiceDataEvent) {
        context
            .getSystemService(ClipboardManager::class.java)
            .setPrimaryClip(ClipData.newPlainText("DMR message", e.text.orEmpty()))
    }
    Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            if (stations) "Stations heard in messages / locations"
            else "Last 100 messages · this session",
            style = MaterialTheme.typography.bodySmall,
        )
        val rows =
            if (stations)
                history.stations.filter { event ->
                    history.targets.none {
                        dmrSameStation(event, (it.lastReport as DmrPacketReport).event)
                    }
                }
            else history.messages
        if (rows.isEmpty() && (!stations || history.targets.isEmpty())) Text("No reports yet.")
        LazyColumn(Modifier.weight(1f).fillMaxWidth()) {
            if (stations)
                items(history.targets, key = { it.id }) { target ->
                    val report = target.lastReport as DmrPacketReport
                    DmrLocationRow(report, { locationDetail = report }, onMap)
                }
            items(rows, key = { "sms:${it.sequence}" }) { e ->
                CollectionRow(
                    title = if (stations) "Radio ${e.radio}" else dmrMessageText(e),
                    subtitle = dmrMessageMetadata(e),
                    meta =
                        dmrMessageFormat(e) +
                            " · " +
                            "%.6f MHz".format(java.util.Locale.US, e.source.channelHz / 1e6),
                    onClick = { detail = e },
                ) { dismiss ->
                    DropdownMenuItem(
                        text = { Text("Details") },
                        onClick = {
                            dismiss()
                            detail = e
                        },
                    )
                    DropdownMenuItem(
                        text = { Text("Copy message") },
                        onClick = {
                            dismiss()
                            copy(e)
                        },
                    )
                    history.locations
                        .firstOrNull { it.event.sequence == e.sequence && it.position != null }
                        ?.let { report ->
                            DropdownMenuItem(
                                text = { Text("Show on map") },
                                onClick = {
                                    dismiss()
                                    onMap(report)
                                },
                            )
                        }
                    if (!stations)
                        DropdownMenuItem(
                            text = { Text("Delete") },
                            onClick = {
                                dismiss()
                                onDelete(e.sequence)
                            },
                        )
                }
            }
        }
    }
    locationDetail?.let { DmrLocationDetails(it, fullscreen) { locationDetail = null } }
    detail?.let { e ->
        ReceiverPanel("DMR message", fullscreen, onDismiss = { detail = null }) {
            TextButton(onClick = { copy(e) }) { Text("Copy message") }
            history.locations
                .firstOrNull { it.event.sequence == e.sequence && it.position != null }
                ?.let { report -> TextButton(onClick = { onMap(report) }) { Text("Show on map") } }
            SelectionContainer { Text(dmrMessageDetails(e)) }
        }
    }
}
