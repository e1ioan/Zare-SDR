package dev.carpathian.sdr

import android.content.SharedPreferences
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.edit
import dev.carpathian.sdr.core.*
import java.util.Locale

internal data class ReceiverSettingsUi(
    val wavActive: Boolean,
    val zoom: Float,
    val squelchDraft: Float,
    val fullscreen: Boolean,
    val autoLevel: Boolean,
    val gainLabel: String,
    val smoothing: Boolean,
    val rate: Int,
    val canChangeRate: Boolean,
    val canStart: Boolean,
    val frequencyHz: Long? = null,
)

/** UI emits intent only; Activity/service retain preferences, source and decoder ownership. */
internal data class ReceiverSettingsActions(
    val lockTuning: (Boolean) -> Unit,
    val zoom: (Float) -> Unit,
    val configureReceiver: (ReceiverSettings) -> Unit,
    val squelchDraft: (Float) -> Unit,
    val fullscreen: (Boolean) -> Unit,
    val displayLevels: () -> Unit,
    val quickRf: () -> Unit,
    val smoothing: (Boolean) -> Unit,
    val rate: (Int) -> Unit,
    val startTest: () -> Unit,
    val displayColors: () -> Unit = displayLevels,
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ReceiverSettingsContent(
    state: RadioState,
    ui: ReceiverSettingsUi,
    actions: ReceiverSettingsActions,
) {
    Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
        HoldRadioLock(state.tuningLocked, actions.lockTuning)
        Text(
            if (state.tuningLocked) "Radio controls locked · hold to unlock"
            else "Hold to lock radio controls"
        )
    }
    ReceiverAppearanceSettings(actions.displayColors)
    val context = androidx.compose.ui.platform.LocalContext.current
    TextButton(onClick = { openOfflineMaps(context) }) { Text("Offline maps") }
    var storageOpen by remember { mutableStateOf(false) }
    TextButton(onClick = { storageOpen = true }) { Text("Storage") }
    if (storageOpen)
        ReceiverPanel("Storage", ui.fullscreen, onDismiss = { storageOpen = false }) {
            ImageStorageSettings()
        }
    HorizontalDivider()
    Text("Audio", style = MaterialTheme.typography.titleSmall)
    LiveRadioMixSetting()
    HorizontalDivider()
    if (state.tuningLocked)
        Text("Radio-changing controls are locked. Audio and Stop remain available.")
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        TextButton(onClick = { actions.zoom(0.5f) }) { Text("Zoom −") }
        TextButton(onClick = { actions.zoom(2f) }) { Text("Zoom +") }
        TextButton(onClick = { actions.zoom(1f / ui.zoom) }) { Text("Full span") }
    }
    Text("${state.receiver.mode} receiver", style = MaterialTheme.typography.titleSmall)
    if (ui.wavActive) Text("Receiver settings do not alter WAV playback.", fontSize = 12.sp)
    if (state.receiver.mode != DemodMode.WFM) {
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            (if (state.receiver.mode == DemodMode.NFM) listOf(12500, 25000)
                else if (state.receiver.mode == DemodMode.AM) listOf(6000, 10000, 16000)
                else listOf(2400, 2800, 3200))
                .forEach { width ->
                    FilterChip(
                        selected = state.receiver.bandwidthHz == width,
                        enabled = !state.tuningLocked,
                        onClick = {
                            if (!state.tuningLocked)
                                actions.configureReceiver(
                                    if (state.receiver.mode == DemodMode.NFM)
                                        state.receiver.copy(nfmBandwidthHz = width)
                                    else if (state.receiver.mode == DemodMode.AM)
                                        state.receiver.copy(amBandwidthHz = width)
                                    else state.receiver.copy(ssbBandwidthHz = width)
                                )
                        },
                        label = { Text("${width/1000.0} kHz") },
                    )
                }
        }
        if (state.receiver.mode in listOf(DemodMode.AM, DemodMode.USB, DemodMode.LSB))
            Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                Switch(
                    checked = state.receiver.amAgc,
                    enabled = !state.tuningLocked,
                    onCheckedChange = {
                        if (!state.tuningLocked)
                            actions.configureReceiver(state.receiver.copy(amAgc = it))
                    },
                )
                Text("Automatic gain", Modifier.padding(start = 8.dp))
            }
        Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            Switch(
                checked = state.receiver.squelchEnabled,
                enabled = !state.tuningLocked,
                onCheckedChange = {
                    if (!state.tuningLocked)
                        actions.configureReceiver(state.receiver.copy(squelchEnabled = it))
                },
            )
            Text(
                "Squelch ${if(state.receiver.squelchEnabled) "on" else "off"}",
                Modifier.padding(start = 8.dp),
            )
        }
        if (state.receiver.squelchEnabled) {
            Text(
                "Threshold ${ui.squelchDraft.toInt()} dBFS · ${if(state.squelchOpen) "open" else "closed"}"
            )
            ReceiverSlider(
                value = ui.squelchDraft,
                onChange = { if (!state.tuningLocked) actions.squelchDraft(it) },
                label = "SQL threshold",
                enabled = !state.tuningLocked,
                onFinish = {
                    actions.configureReceiver(
                        state.receiver.copy(squelchDbfs = ui.squelchDraft.toInt())
                    )
                },
                range = -100f..-20f,
            )
        }
        Text("Channel %.1f dBFS".format(Locale.US, state.channelDbfs), fontSize = 12.sp)
    } else Text("200 kHz channel · 50 µs de-emphasis", fontSize = 12.sp)
    if (state.receiver.mode == DemodMode.USB || state.receiver.mode == DemodMode.LSB)
        Text("Fine tuning: 100/500 Hz steps.", fontSize = 12.sp)
    Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
        Switch(checked = ui.fullscreen, onCheckedChange = actions.fullscreen)
        Text("Hide navigation bar", Modifier.padding(start = 8.dp))
    }
    TextButton(onClick = { actions.displayLevels() }) {
        Text("Display levels · ${if(ui.autoLevel) "Auto" else "Manual"}")
    }
    TextButton(onClick = { actions.quickRf() }) { Text("RF gain / SQL · ${ui.gainLabel}") }
    Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
        Switch(checked = ui.smoothing, onCheckedChange = actions.smoothing)
        Text("Smooth spectrum", Modifier.padding(start = 8.dp))
    }
    HorizontalDivider()
    val capabilities = rememberReceiverCapabilities(state)
    val centerHz =
        if (state.running) state.config.frequencyHz else ui.frequencyHz ?: state.config.frequencyHz
    val rates = remember(capabilities, centerHz) { receiverRateChoices(capabilities, centerHz) }
    val selectedRate = if (state.running) state.config.sampleRate else ui.rate
    Text(
        if (state.running) "IQ sample rate · stop to change" else "IQ sample rate",
        style = MaterialTheme.typography.titleSmall,
    )
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        rates.forEach { choice ->
            FilterChip(
                selected = choice.rate == selectedRate && choice.available,
                onClick = { actions.rate(choice.rate) },
                label = { Text(choice.label) },
                enabled = choice.available && ui.canChangeRate && !state.tuningLocked,
            )
        }
    }
    OutlinedButton(onClick = actions.startTest, enabled = ui.canStart && !state.tuningLocked) {
        Text("${state.receiver.mode} test")
    }
}

internal data class ReceiverRateChoice(val rate: Int, val label: String, val bands: String?) {
    val available: Boolean
        get() = bands == null
}

internal fun receiverRateChoices(
    capabilities: Capabilities?,
    centerHz: Long,
): List<ReceiverRateChoice> {
    return capabilities?.sampleRatesAt(centerHz).orEmpty().map { rate ->
        val label =
            capabilities?.modeFor(RadioConfig(centerHz, rate))?.rateLabel() ?: formatIqRate(rate)
        ReceiverRateChoice(rate, label, null)
    }
}

/** All acquisition controls render the exact modes for the proposed hardware center. */
@Composable
internal fun SourceRateMenu(
    capabilities: Capabilities?,
    centerHz: Long,
    selectedRate: Int,
    enabled: Boolean,
    onSelect: (Int) -> Unit,
) {
    val choices = remember(capabilities, centerHz) { receiverRateChoices(capabilities, centerHz) }
    val current = choices.firstOrNull { it.rate == selectedRate }
    var open by remember(capabilities, centerHz) { mutableStateOf(false) }
    Box {
        TextButton(onClick = { open = true }, enabled = enabled && choices.isNotEmpty()) {
            Text(
                "IQ rate · " +
                    (current?.label ?: if (choices.isEmpty()) "No source modes" else "Choose rate")
            )
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            choices.forEach { choice ->
                DropdownMenuItem(
                    text = { Text(choice.label) },
                    onClick = {
                        open = false
                        onSelect(choice.rate)
                    },
                )
            }
        }
    }
}

@Composable
internal fun LiveRadioMixSetting() {
    val prefs = LocalContext.current.getSharedPreferences("radio", 0)
    var enabled by remember(prefs) { mutableStateOf(prefs.getBoolean(MIX_LIVE_RADIO, false)) }
    DisposableEffect(prefs) {
        val listener =
            SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
                if (key == null || key == MIX_LIVE_RADIO)
                    enabled = prefs.getBoolean(MIX_LIVE_RADIO, false)
            }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        enabled = prefs.getBoolean(MIX_LIVE_RADIO, false)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(
            value = enabled,
            role = Role.Switch,
        ) {
            prefs.edit { putBoolean(MIX_LIVE_RADIO, it) }
        },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Text("Mix live radio with other apps")
            Text(
                "Keep music or podcasts playing. Use VOL to balance the radio.",
                style = MaterialTheme.typography.bodySmall,
            )
        }
        Switch(checked = enabled, onCheckedChange = null)
    }
}
