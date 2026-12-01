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
import java.text.DateFormat
import java.util.Date
import java.util.Locale

private fun YsfObservation.time() =
    wall?.let {
        DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.MEDIUM).format(Date(it))
    } ?: "IQ sample $sample"

private fun YsfObservation.who() =
    listOf(
            identity.source ?: identity.sourceId ?: "Unknown caller",
            identity.destination ?: identity.destinationId ?: "Unknown destination",
        )
        .joinToString(" → ")

@Composable
internal fun YsfWorkspace(
    fullscreen: Boolean,
    onDismiss: () -> Unit,
    onEnabled: (Boolean) -> Unit,
) {
    val v by YsfRuntime.state.collectAsStateWithLifecycle()
    val targets by RadioService.radio.receivedTargets.state.collectAsStateWithLifecycle()
    var settings by rememberSaveable { mutableStateOf(false) }
    var page by rememberSaveable { mutableIntStateOf(0) }
    var detail by remember { mutableStateOf<YsfCall?>(null) }
    var selected by rememberSaveable { mutableStateOf<String?>(null) }
    DecoderWorkspace(
        "YSF",
        fullscreen,
        onDismiss,
        status = { DecoderStatus(v.status, v.enabled, onEnabled) },
        actions = {
            IconButton(onClick = { settings = true }) {
                Icon(painterResource(R.drawable.ic_decoder_settings), "YSF settings")
            }
        },
    ) {
        val controls: @Composable ColumnScope.() -> Unit = {
            ExternalVoiceAvailabilityNotice()
            val active = v.current
            if (active != null) {
                Text(
                    active.latest.who(),
                    Modifier.clickable { detail = active },
                    style = MaterialTheme.typography.titleMedium,
                )
                Text("${active.latest.frame.mode} · ${active.start.time()}")
            } else Text("No active call")
            DecoderTabs(listOf("Calls", "Data", "Map"), page) { page = it }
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
                                Text("${call.latest.frame.mode} · ${call.start.time()}")
                            }
                            HorizontalDivider()
                        }
                    }
                1 ->
                    LazyColumn {
                        items(v.data.asReversed()) { msg ->
                            Text("${msg.at.identity.source ?: "Unknown sender"} · ${msg.at.time()}")
                            Text(
                                "${msg.bytes.size} bytes · " +
                                    msg.bytes.take(64).joinToString(" ") { "%02X".format(it) } +
                                    if (msg.bytes.size > 64) " …" else ""
                            )
                            msg.fix?.let { fix ->
                                TextButton(
                                    onClick = {
                                        selected = "ysf:${msg.at.identity.source}"
                                        page = 2
                                    }
                                ) {
                                    Text(
                                        String.format(
                                            Locale.US,
                                            "Map · %.5f, %.5f",
                                            fix.latitude,
                                            fix.longitude,
                                        )
                                    )
                                }
                            }
                            HorizontalDivider()
                        }
                    }
                2 -> {
                    val stations = targets.filter { it.protocol == "ysf" }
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
            title = { Text("YSF settings") },
            text = {
                Column {
                    Text("History entries · ${length.toInt()}")
                    Slider(
                        length,
                        { length = it },
                        valueRange = 1f..256f,
                        onValueChangeFinished = { YsfRuntime.setLimit(length.toInt()) },
                    )
                    Text("FICH rejects ${v.badFich} · DCH rejects ${v.badDch}")
                    Text("Voice erasures ${v.erasures} · Audio drops ${v.audioDrops}")
                    if (v.loss.isNotBlank()) Text(v.loss)
                }
            },
            confirmButton = { TextButton(onClick = { settings = false }) { Text("Close") } },
        )
    }
    detail?.let { call ->
        val at = call.latest
        val id = at.identity
        AlertDialog(
            onDismissRequest = { detail = null },
            title = { Text("Call details") },
            text = {
                Column {
                    Text(at.who())
                    Text(at.frame.mode)
                    Text(String.format(Locale.US, "%.5f MHz", at.hz / 1e6))
                    at.frame.dg?.let { Text(String.format(Locale.US, "DG-ID %02d", it)) }
                    id.sourceId?.let { Text("Source radio ID $it") }
                    id.destinationId?.let { Text("Destination radio ID $it") }
                    id.uplink?.let { Text("Uplink $it") }
                    id.downlink?.let { Text("Downlink $it") }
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
