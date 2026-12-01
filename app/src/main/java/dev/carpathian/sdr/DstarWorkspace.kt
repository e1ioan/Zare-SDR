package dev.carpathian.sdr

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.carpathian.sdr.core.decoders.DstarPositionReport
import java.text.DateFormat
import java.util.Date
import java.util.Locale

private fun DstarObservation.time() =
    wall?.let {
        DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.MEDIUM).format(Date(it))
    } ?: "IQ sample $sample"

private fun DstarObservation.who() =
    listOf(header.my.trim(), header.suffix.trim()).filter(String::isNotEmpty).joinToString("/") +
        " → " +
        header.your.trim()

@Composable
internal fun DstarWorkspace(
    fullscreen: Boolean,
    onDismiss: () -> Unit,
    onEnabled: (Boolean) -> Unit,
) {
    val v by DstarRuntime.state.collectAsStateWithLifecycle()
    val targets by RadioService.radio.receivedTargets.state.collectAsStateWithLifecycle()
    var settings by rememberSaveable { mutableStateOf(false) }
    var page by rememberSaveable { mutableIntStateOf(0) }
    var detail by remember { mutableStateOf<DstarCall?>(null) }
    var selected by rememberSaveable { mutableStateOf<String?>(null) }
    LaunchedEffect(page, v.unread, v.newPositions) { DstarRuntime.seen(page) }
    DecoderWorkspace(
        "D-STAR DV",
        fullscreen,
        onDismiss,
        status = { DecoderStatus(v.status, v.enabled, onEnabled) },
        actions = {
            IconButton(onClick = { settings = true }) {
                Icon(painterResource(R.drawable.ic_decoder_settings), "D-STAR settings")
            }
        },
    ) {
        val controls: @Composable ColumnScope.() -> Unit = {
            if (!BuildConfig.DMR_VOICE_ENABLED) {
                val version by ExternalVoiceCodec.connectedVersion.collectAsStateWithLifecycle()
                if (version == 0) ExternalVoiceAvailabilityNotice("D-STAR")
                else if (version == 1)
                    Text("Voice plugin update needed", style = MaterialTheme.typography.bodySmall)
            }
            val active = v.current
            if (active != null) {
                Text(
                    active.latest.who(),
                    Modifier.clickable { detail = active },
                    style = MaterialTheme.typography.titleMedium,
                )
                Text(active.start.time())
            } else Text("No active call")
            DecoderTabs(
                listOf("Calls", "Messages", "Map"),
                page,
                listOf(0, v.unread, v.newPositions),
            ) {
                page = it
            }
        }
        val results: @Composable ColumnScope.() -> Unit = {
            when (page) {
                0 ->
                    LazyColumn {
                        items(v.calls.asReversed()) { call ->
                            Column(
                                Modifier.fillMaxWidth()
                                    .clickable { detail = call }
                                    .padding(vertical = 6.dp)
                            ) {
                                Text(call.latest.who())
                                Text("${call.start.time()} · ${call.reason.orEmpty()}")
                            }
                            HorizontalDivider()
                        }
                    }
                1 ->
                    LazyColumn {
                        items(v.messages.asReversed()) { msg ->
                            Text("${msg.at.header.my.trim()} · ${msg.at.time()}")
                            Text(msg.text)
                            Text(
                                "Complete · no checksum",
                                style = MaterialTheme.typography.bodySmall,
                            )
                            HorizontalDivider()
                        }
                    }
                2 -> {
                    val stations = targets.filter { it.protocol == "dstar" }
                    val station = stations.firstOrNull { it.id == selected }
                    station?.position?.let {
                        Text(
                            String.format(
                                Locale.US,
                                "%s · %.5f, %.5f",
                                station.name,
                                it.latitude,
                                it.longitude,
                            )
                        )
                    }
                    (station?.lastReport as? DstarPositionReport)?.let { report ->
                        val fix = report.fix
                        val info =
                            listOfNotNull(
                                fix.kind,
                                fix.gpsTime?.let { "GNSS $it" },
                                fix.altitudeMeters?.let { String.format(Locale.US, "%.0f m", it) },
                                fix.speedKnots?.let { String.format(Locale.US, "%.1f kn", it) },
                                fix.course?.let { String.format(Locale.US, "%.0f°", it) },
                            )
                        Text(info.joinToString(" · "), style = MaterialTheme.typography.bodySmall)
                    }
                    ReceivedTargetMap(
                        stations,
                        Modifier.fillMaxWidth().weight(1f),
                        onSelect = { selected = it },
                    )
                }
            }
        }
        if (decoderLandscape())
            DecoderLandscapeBody(
                results = { pane ->
                    Column(pane.verticalScroll(rememberScrollState()), content = controls)
                },
                inspector = results,
            )
        else {
            controls()
            results()
        }
    }
    if (settings) {
        var length by remember(v.limit) { mutableFloatStateOf(v.limit.toFloat()) }
        AlertDialog(
            onDismissRequest = { settings = false },
            title = { Text("D-STAR settings") },
            text = {
                Column {
                    Text("History entries · ${length.toInt()}")
                    Slider(
                        length,
                        { length = it },
                        valueRange = 1f..256f,
                        onValueChangeFinished = { DstarRuntime.setLimit(length.toInt()) },
                    )
                    Text("Rejected radio headers ${v.rejected}")
                    Text("Voice erasures ${v.erasures} · Audio drops ${v.audioDrops}")
                    if (v.loss.isNotBlank()) Text(v.loss)
                }
            },
            confirmButton = { TextButton(onClick = { settings = false }) { Text("Close") } },
        )
    }
    detail?.let { call ->
        val at = call.latest
        val id = at.header
        AlertDialog(
            onDismissRequest = { detail = null },
            title = { Text("Call details") },
            text = {
                Column {
                    Text(at.who())
                    Text(String.format(Locale.US, "%.5f MHz", at.hz / 1e6))
                    Text("RPT1 ${id.rpt1.trimEnd()} · RPT2 ${id.rpt2.trimEnd()}")
                    Text("Flags ${id.flags.joinToString(" ") { "%02X".format(it) }}")
                    Text(
                        if (call.lateEntry) "Acquired from repeated header"
                        else "Acquired from initial header"
                    )
                    call.reason?.let { Text(it) }
                    Text("Start ${call.start.time()} · IQ sample ${call.start.sample}")
                    val end = call.end
                    if (end != null) Text("End ${end.time()} · IQ sample ${end.sample}")
                    else Text("Last received ${at.time()} · IQ sample ${at.sample}")
                }
            },
            confirmButton = { TextButton(onClick = { detail = null }) { Text("Close") } },
        )
    }
}
