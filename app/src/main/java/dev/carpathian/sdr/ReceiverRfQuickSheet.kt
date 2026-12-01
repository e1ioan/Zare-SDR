package dev.carpathian.sdr

import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.*
import dev.carpathian.sdr.core.*
import java.util.Locale
import kotlin.math.abs

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun RfQuickSheet(
    state: RadioState,
    fullscreen: Boolean,
    onDismiss: () -> Unit,
    onGain: (Int?) -> Unit,
    onIntegerControls: (Map<String, Int>) -> Unit,
    onReceiver: (ReceiverSettings) -> Unit,
) {
    val controls =
        if (state.running) state.rfControls
        else
            listOf(
                DeviceControl.IndexedGain("tuner.gain", "Tuner gain", GainCapabilities.Indexed())
            )
    var sql by
        remember(state.receiver.squelchDbfs) {
            mutableFloatStateOf(state.receiver.squelchDbfs.toFloat())
        }
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        LiveImageLayerAnchor()
        val window = (LocalView.current.parent as? DialogWindowProvider)?.window
        DisposableEffect(window, fullscreen) {
            window?.let { w ->
                WindowCompat.getInsetsController(w, w.decorView).apply {
                    hide(WindowInsetsCompat.Type.statusBars())
                    if (fullscreen) hide(WindowInsetsCompat.Type.navigationBars())
                    systemBarsBehavior =
                        WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                }
            }
            onDispose {}
        }
        Column(
            Modifier.fillMaxWidth()
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "RF gain / SQL",
                    style = MaterialTheme.typography.titleLarge,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = onDismiss) { Text("Close") }
            }
            if (state.tuningLocked) Text("Radio controls locked · hold the lock control to unlock")
            if (state.running) state.rfControlStatus?.let { Text(it) }
            val integers = controls.filterIsInstance<DeviceControl.IntegerDeviceControl>()
            if (integers.isNotEmpty())
                IntegerRfControls(
                    integers,
                    state.programmedControls,
                    !state.tuningLocked,
                    onIntegerControls,
                )
            controls.forEach { control ->
                when (control) {
                    is DeviceControl.Fixed -> Text("${control.label} · ${control.value}")
                    is DeviceControl.IndexedGain -> IndexedRfGain(control, state, onGain)
                    is DeviceControl.IntegerDeviceControl -> Unit
                }
            }
            if (state.receiver.mode != DemodMode.WFM) {
                HorizontalDivider()
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Switch(
                        state.receiver.squelchEnabled,
                        enabled = !state.tuningLocked,
                        onCheckedChange = {
                            RadioService.radio.userCommands.run {
                                onReceiver(state.receiver.copy(squelchEnabled = it))
                            }
                        },
                    )
                    Text(
                        "SQL · ${if(state.receiver.squelchEnabled) "${sql.toInt()} dBFS" else "Off"}"
                    )
                }
                if (state.receiver.squelchEnabled)
                    ReceiverSlider(
                        sql,
                        { sql = it },
                        Modifier.fillMaxWidth(),
                        range = -100f..-20f,
                        label = "SQL threshold",
                        enabled = !state.tuningLocked,
                        onFinish = {
                            RadioService.radio.userCommands.run {
                                onReceiver(state.receiver.copy(squelchDbfs = sql.toInt()))
                            }
                        },
                    )
            }
        }
    }
}

@Composable
private fun IndexedRfGain(
    control: DeviceControl.IndexedGain,
    state: RadioState,
    onGain: (Int?) -> Unit,
) {
    val options = control.options
    val maxIndex =
        options.count?.minus(1) ?: maxOf(28, state.config.gainIndex?.coerceAtMost(1023) ?: 0)
    var manual by
        remember(state.sourceId, state.config.gainIndex, maxIndex) {
            mutableStateOf(maxIndex >= 0 && (state.config.gainIndex != null || !options.automatic))
        }
    var index by
        remember(state.sourceId, state.config.gainIndex, maxIndex) {
            mutableIntStateOf((state.config.gainIndex ?: 14).coerceIn(0, maxOf(0, maxIndex)))
        }
    var error by remember(state.sourceId) { mutableStateOf<String?>(null) }
    Text(
        if (state.digitalAgcOffRequested) "Digital AGC: off requested"
        else "Digital AGC: status unavailable",
        style = MaterialTheme.typography.bodySmall,
    )
    if (options.automatic && maxIndex >= 0) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Switch(
                manual,
                enabled = !state.tuningLocked,
                onCheckedChange = {
                    manual = it
                    error = null
                },
            )
            Text(if (manual) "${control.label} · Manual" else "${control.label} · Auto")
        }
    } else if (options.automatic) {
        Text("${control.label} · Auto")
    }
    if (manual) {
        Text("Gain step $index")
        if (maxIndex > 0)
            Slider(
                value = index.toFloat(),
                onValueChange = {
                    index = it.toInt()
                    error = null
                },
                valueRange = 0f..maxIndex.toFloat(),
                steps = maxIndex - 1,
                enabled = !state.tuningLocked,
            )
    }
    Text("Gain changes end recordings.", style = MaterialTheme.typography.bodySmall)
    error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    Button(
        onClick = {
            try {
                val value = if (manual) index else null
                options.validate(value)
                RadioService.radio.userCommands.run { onGain(value) }
                error = null
            } catch (e: Exception) {
                error = e.message ?: "Invalid gain index"
            }
        },
        enabled =
            (options.automatic || maxIndex >= 0) &&
                !state.tuningLocked &&
                (!state.running || (!state.simulated && !state.replay)),
    ) {
        Text("Apply RF gain")
    }
}

@Composable
private fun IntegerRfControls(
    controls: List<DeviceControl.IntegerDeviceControl>,
    programmed: Map<String, Int>,
    unlocked: Boolean,
    onApply: (Map<String, Int>) -> Unit,
) {
    var draft by
        remember(controls, programmed) {
            mutableStateOf(
                controls.associate { control ->
                    control.id to
                        (programmed[control.id] ?: control.defaultValue).coerceIn(control.values)
                }
            )
        }
    var error by remember(controls, programmed) { mutableStateOf<String?>(null) }
    controls.forEach { control ->
        val value = draft.getValue(control.id)
        if (control.toggle) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Switch(
                    checked = value == 1,
                    onCheckedChange = {
                        draft = draft + (control.id to if (it) 1 else 0)
                        error = null
                    },
                    enabled = unlocked && programmed.isNotEmpty(),
                )
                Text("${control.label} · ${if (value == 1) "On" else "Off"}")
            }
        } else Text("${control.label} · $value ${control.unit}")
        control.description?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        if (!control.toggle && control.values.first != control.values.last)
            Slider(
                value = value.toFloat(),
                onValueChange = {
                    draft = draft + (control.id to it.toInt())
                    error = null
                },
                valueRange = control.values.first.toFloat()..control.values.last.toFloat(),
                steps = (control.values.last - control.values.first - 1).coerceAtLeast(0),
                enabled = unlocked && programmed.isNotEmpty(),
            )
    }
    Text(
        "Applying RF settings ends recordings. Automatic changes do not restart reception.",
        style = MaterialTheme.typography.bodySmall,
    )
    error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    Button(
        enabled = unlocked && programmed.isNotEmpty() && draft != programmed,
        onClick = {
            runCatching { RadioService.radio.userCommands.run { onApply(draft) } }
                .onFailure { error = it.message ?: "Cannot apply RF gain" }
        },
    ) {
        Text("Apply RF gain")
    }
}
