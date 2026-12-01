package dev.carpathian.sdr

import android.content.Context
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.carpathian.sdr.core.decoders.M17PositionReport
import java.text.DateFormat
import java.util.Date

private fun M17Observation.time(): String =
    observedMillis?.let {
        DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.MEDIUM).format(Date(it))
    } ?: "IQ sample $sample"

@Composable
internal fun DigitalVoiceWorkspace(
    id: String,
    fullscreen: Boolean,
    onDismiss: () -> Unit,
    onEnabled: (Boolean) -> Unit,
    radioState: RadioState,
) {
    if (id == "DSTAR") {
        DstarWorkspace(fullscreen, onDismiss, onEnabled)
        return
    }
    if (id == "YSF") {
        YsfWorkspace(fullscreen, onDismiss, onEnabled)
        return
    }
    if (id == "DMR") {
        DmrPanel(RadioService.radio.dmr, fullscreen, onDismiss, onEnabled, audioState = radioState)
        return
    }
    val appContext = LocalContext.current.applicationContext
    LaunchedEffect(appContext) {
        M17Runtime.restore(appContext.getSharedPreferences("radio", Context.MODE_PRIVATE))
    }
    val view by M17Runtime.state.collectAsStateWithLifecycle()
    val targets by RadioService.radio.receivedTargets.state.collectAsStateWithLifecycle()
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var selected by rememberSaveable { mutableStateOf<String?>(null) }
    var settings by rememberSaveable { mutableStateOf(false) }
    val keyScope = rememberCoroutineScope()
    DecoderWorkspace(
        "M17",
        fullscreen,
        onDismiss,
        status = { DecoderStatus(view.status, view.enabled, onEnabled) },
        actions = {
            IconButton(onClick = { settings = true }) {
                Icon(painterResource(R.drawable.ic_decoder_settings), "M17 settings")
            }
        },
    ) {
        val controls: @Composable ColumnScope.() -> Unit = {
            val active = view.current
            if (active == null) Text("No active call") else M17CallRow(active, true)
            DecoderTabs(listOf("Calls", "Data", "Map"), tab) { tab = it }
        }
        val results: @Composable ColumnScope.() -> Unit = {
            when (tab) {
                0 ->
                    LazyColumn {
                        items(view.calls.asReversed()) {
                            M17CallRow(it, false)
                            HorizontalDivider()
                        }
                    }
                1 ->
                    LazyColumn {
                        items(view.messages.asReversed()) { message ->
                            val d = message.data
                            if (message.at.link.encrypted) Text(message.at.link.protection)
                            Text(
                                "${message.at.link.source} → ${message.at.link.destination} · ${message.at.time()}"
                            )
                            Text(
                                d.sms
                                    ?: ((d.protocolId?.let { "Protocol 0x${it.toString(16)}" }
                                        ?: "Auxiliary data") +
                                        " · " +
                                        d.bytes.joinToString(" ") { "%02X".format(it) })
                            )
                            HorizontalDivider()
                        }
                    }
                2 -> {
                    val stations = targets.filter { it.protocol == "m17" }
                    val report =
                        stations.firstOrNull { it.id == selected }?.lastReport as? M17PositionReport
                    report?.let {
                        val fix = it.fix
                        Text("%s · %.5f, %.5f".format(it.callsign, fix.latitude, fix.longitude))
                        val fields =
                            listOfNotNull(
                                fix.altitudeM?.let { altitude -> "$altitude m" },
                                fix.courseDeg?.let { course -> "$course°" },
                                fix.speedKmh?.let { speed -> "$speed km/h" },
                                fix.radiusM?.let { radius -> "Radius $radius m" },
                            )
                        if (fields.isNotEmpty()) Text(fields.joinToString(" · "))
                    }
                    ReceivedTargetMap(
                        stations,
                        Modifier.fillMaxWidth().weight(1f),
                        onSelect = { selected = it },
                    )
                }
            }
        }
        if (decoderLandscape()) {
            DecoderLandscapeBody(
                results = { pane ->
                    Column(pane.verticalScroll(rememberScrollState()), content = controls)
                },
                inspector = results,
            )
        } else {
            controls()
            results()
        }
    }
    if (settings) {
        ReceiverPanel("M17 settings", fullscreen, onDismiss = { settings = false }) {
            M17SessionKeyControl(fullscreen, radioState, view, keyScope)
            var length by remember(view.limit) { mutableFloatStateOf(view.limit.toFloat()) }
            Text("History entries · ${length.toInt()}")
            Slider(
                length,
                { length = it },
                valueRange = 1f..256f,
                onValueChangeFinished = { M17Runtime.limit(length.toInt()) },
            )
            Text(
                "Rejected frames or packets · ${view.rejected}   Audio drops · ${view.audioDrops}",
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

@Composable
private fun M17CallRow(call: M17Call, active: Boolean) {
    val link = call.latest.link
    Column(Modifier.fillMaxWidth().padding(vertical = 5.dp)) {
        Text("${link.source} → ${link.destination}", style = MaterialTheme.typography.titleMedium)
        Text("CAN ${link.can} · ${link.mode} · " + link.protection)
        Text("%.5f MHz".format(call.latest.hz / 1e6))
        Text(if (active) call.start.time() else "${call.start.time()} – ${call.latest.time()}")
    }
}

@Composable
internal fun digitalVoiceStatus(id: String): String {
    if (id == "DSTAR") return DstarRuntime.state.collectAsStateWithLifecycle().value.status
    if (id == "YSF") return YsfRuntime.state.collectAsStateWithLifecycle().value.status
    if (id == "M17") return M17Runtime.state.collectAsStateWithLifecycle().value.status
    val dmr by RadioService.radio.dmr.state.collectAsStateWithLifecycle()
    val auto by
        requireNotNull(RadioService.radio.dmr.autoRecorder).status.collectAsStateWithLifecycle()
    val status =
        if (
            !BuildConfig.DMR_VOICE_ENABLED &&
                !ExternalVoiceCodec.connected.collectAsStateWithLifecycle().value &&
                dmr.enabled &&
                dmr.failure == null &&
                !dmr.finished &&
                dmr.source != null
        )
            "DMR · monitoring data and calls"
        else dmr.status
    return status +
        when {
            auto == "Recording DMR IQ" -> " · ● IQ REC"
            auto.startsWith("Auto IQ stopped") -> " · IQ recording error"
            else -> ""
        }
}
