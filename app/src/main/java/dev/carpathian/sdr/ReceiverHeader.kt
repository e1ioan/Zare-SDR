@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)

package dev.carpathian.sdr

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.pointerInteropFilter
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.edit
import dev.carpathian.sdr.channels.AppTabs
import dev.carpathian.sdr.core.DemodMode
import dev.carpathian.sdr.core.DisplayLevels
import dev.carpathian.sdr.core.FrequencyViewport
import dev.carpathian.sdr.core.KnownBands
import dev.carpathian.sdr.core.RdsAvailability
import dev.carpathian.sdr.core.SpectrumGuide
import dev.carpathian.sdr.core.StationPreset
import dev.carpathian.sdr.core.WaterfallHistory
import dev.carpathian.sdr.core.WavPhase
import dev.carpathian.sdr.core.WavPlaybackState
import java.util.Locale

private val Cyan: Color
    @Composable get() = receiverChrome(Color(0xFF4DD3E4))
private val Muted: Color
    @Composable get() = receiverChrome(Color(0xFF9AAFBF))

internal fun receiverSourceLabel(state: RadioState, wavActive: Boolean, usb: UsbInventory): String =
    when {
        wavActive -> "WAV file"
        !state.running -> usb.receiverLabel
        state.replay -> "IQ replay"
        state.simulated -> "FM test"
        else -> state.sourceCapabilities?.name ?: "Receiver"
    }

@Composable
internal fun ReceiverHeader(
    source: String,
    state: RadioState,
    wav: WavPlaybackState,
    starting: Boolean,
    landscape: Boolean,
    expanded: Boolean,
    onExpand: () -> Unit,
    activeDecoder: String?,
    onPanel: (String) -> Unit,
    onQuick: () -> Unit,
    onIdentify: (Long) -> Unit,
    onFoxHunt: () -> Unit = {}, // component:foxhunt:line
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    var mainMenu by remember { mutableStateOf(false) }
    var spectrogramMenu by remember { mutableStateOf(false) }
    var decoderMenu by remember { mutableStateOf(false) }
    CutoutTopBar(
        start = {
            Text(
                "ZARE · ${source.uppercase(Locale.ROOT)}",
                color = Cyan,
                fontSize = 14.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.fillMaxWidth(),
            )
        },
        end = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                val status =
                    when {
                        wav.active -> if (wav.phase == WavPhase.PAUSED) "PAUSED" else "WAV"
                        starting -> "OPENING"
                        state.running && state.samples == 0L -> "CONNECTING"
                        state.running && state.replay -> "REPLAY"
                        state.running && state.simulated -> "TEST"
                        state.running -> "LIVE"
                        else -> "STOPPED"
                    }
                val live = status == "LIVE"
                Surface(
                    modifier = Modifier.weight(1f, fill = false),
                    shape = RoundedCornerShape(8.dp),
                    color = if (live) receiverChrome(Color(0xFF123C3C)) else Color.Transparent,
                ) {
                    Text(
                        if (live) "● LIVE" else status,
                        color = if (live) Cyan else Muted,
                        fontSize = if (live) 13.sp else 11.sp,
                        fontWeight = if (live) FontWeight.ExtraBold else FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 3.dp),
                    )
                }
                PhoneBatteryIndicator(
                    room =
                        androidx.compose.ui.platform.LocalDensity.current.fontScale <= 1.3f &&
                            LocalWindowInfo.current.containerSize.width >=
                                with(LocalDensity.current) {
                                    (if (landscape) 700.dp else 400.dp).toPx()
                                }
                )
                if (landscape)
                    TextButton(
                        onClick = { onExpand() },
                        contentPadding = PaddingValues(horizontal = 6.dp),
                    ) {
                        Text(if (expanded) "Restore" else "Expand", fontSize = 11.sp, maxLines = 1)
                    }
                Box {
                    IconButton(
                        onClick = { mainMenu = true },
                        modifier =
                            Modifier.size(44.dp).semantics { contentDescription = "Receiver menu" },
                    ) {
                        Text("⋮", fontSize = 22.sp, color = Muted)
                    }
                    DropdownMenu(expanded = mainMenu, onDismissRequest = { mainMenu = false }) {
                        DropdownMenuItem(
                            text = { Text("Identify signal") },
                            onClick = {
                                mainMenu = false
                                onIdentify(state.config.frequencyHz + state.channelOffsetHz)
                            },
                        )
                        DropdownMenuItem(
                            text = { Text("Decoders") },
                            trailingIcon = { Text("▸") },
                            onClick = {
                                mainMenu = false
                                decoderMenu = true
                            },
                        )
                        DropdownMenuItem(
                            text = { Text(FAVORITES_SCAN_PANEL) },
                            onClick = {
                                mainMenu = false
                                onPanel(FAVORITES_SCAN_PANEL)
                            },
                        )
                        // component:foxhunt:begin
                        DropdownMenuItem(
                            text = { Text("Fox hunt") },
                            onClick = {
                                mainMenu = false
                                onFoxHunt()
                            },
                        )
                        // component:foxhunt:end
                        HorizontalDivider()
                        DropdownMenuItem(
                            text = { Text("RF gain / SQL") },
                            onClick = {
                                mainMenu = false
                                onQuick()
                            },
                        )
                        DropdownMenuItem(
                            text = { Text("Display") },
                            onClick = {
                                mainMenu = false
                                onPanel("Display levels")
                            },
                        )
                        DropdownMenuItem(
                            text = { Text("Known bands") },
                            onClick = {
                                mainMenu = false
                                onPanel("Bands")
                            },
                        )
                        DropdownMenuItem(
                            text = {
                                Text(
                                    "Double-tap peak snapping · ${if(context.getSharedPreferences("radio",0).getBoolean("peakSnap",false)) "On" else "Off"}"
                                )
                            },
                            onClick = {
                                RadioService.radio.userCommands.run {
                                    val preferences = context.getSharedPreferences("radio", 0)
                                    preferences.edit {
                                        putBoolean(
                                            "peakSnap",
                                            !preferences.getBoolean("peakSnap", false),
                                        )
                                    }
                                }
                                mainMenu = false
                            },
                        )
                        DropdownMenuItem(
                            text = {
                                Text(
                                    "Volume buttons tune · ${if(context.getSharedPreferences("radio",0).getBoolean("volumeKeysTune",false)) "On" else "Off"}"
                                )
                            },
                            onClick = {
                                RadioService.radio.userCommands.run {
                                    val preferences = context.getSharedPreferences("radio", 0)
                                    preferences.edit {
                                        putBoolean(
                                            "volumeKeysTune",
                                            !preferences.getBoolean("volumeKeysTune", false),
                                        )
                                    }
                                }
                                mainMenu = false
                            },
                        )
                        HorizontalDivider()
                        DropdownMenuItem(
                            text = { Text("Quick help") },
                            onClick = {
                                mainMenu = false
                                onPanel("Quick help")
                            },
                        )
                        DropdownMenuItem(
                            text = { Text("Settings") },
                            onClick = {
                                mainMenu = false
                                onPanel("Controls")
                            },
                        )
                        DropdownMenuItem(
                            text = { Text("Diagnostics") },
                            onClick = {
                                mainMenu = false
                                onPanel("Diagnostics")
                            },
                        )
                        DropdownMenuItem(
                            text = { Text("About") },
                            onClick = {
                                mainMenu = false
                                onPanel("About")
                            },
                        )
                    }
                    DropdownMenu(
                        expanded = decoderMenu,
                        onDismissRequest = { decoderMenu = false },
                    ) {
                        DecoderMenuItems(
                            active = activeDecoder,
                            flatGroups = true,
                            enabled = !state.tuningLocked,
                            onOff = {
                                activeDecoder?.let { RadioService.selection.setEnabled(it, false) }
                                decoderMenu = false
                            },
                            onSelect = { id ->
                                decoderMenu = false
                                onPanel(id)
                            },
                        )
                        HorizontalDivider()
                        DropdownMenuItem(
                            text = { Text("Spectrogram") },
                            trailingIcon = { Text("▸") },
                            onClick = {
                                decoderMenu = false
                                spectrogramMenu = true
                            },
                        )
                    }
                    DropdownMenu(
                        expanded = spectrogramMenu,
                        onDismissRequest = { spectrogramMenu = false },
                    ) {
                        val monitoring by RadioService.radio.textMonitor.ui.collectAsState()
                        val wavs = RadioService.radio.textMonitor.wavs
                        val autoSave by wavs.enabled.collectAsState()
                        val tuned = state.config.frequencyHz + state.channelOffsetHz
                        DropdownMenuItem(
                            text = { Text("Detect spectrogram text") },
                            trailingIcon = {
                                Checkbox(checked = monitoring.hz == tuned, onCheckedChange = null)
                            },
                            enabled =
                                state.running &&
                                    state.receiver.mode == DemodMode.NFM &&
                                    !wav.active,
                            onClick = {
                                spectrogramMenu = false
                                RadioService.radio.setTextMonitoring(
                                    monitoring.hz != tuned,
                                    state.sourceId,
                                    tuned,
                                    context.cacheDir,
                                )
                            },
                        )
                        DropdownMenuItem(
                            text = { Text("Auto-save spectrogram WAV") },
                            trailingIcon = { Checkbox(checked = autoSave, onCheckedChange = null) },
                            enabled =
                                state.running &&
                                    state.receiver.mode == DemodMode.NFM &&
                                    !wav.active &&
                                    !state.tuningLocked,
                            onClick = {
                                RadioService.radio.userCommands.run { wavs.setEnabled(!autoSave) }
                                spectrogramMenu = false
                            },
                        )
                    }
                }
            }
        },
    )
}
