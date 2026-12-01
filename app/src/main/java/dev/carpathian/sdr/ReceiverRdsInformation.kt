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
private val Gold: Color
    @Composable get() = receiverChrome(Color(0xFFE7B35B))
private val Muted: Color
    @Composable get() = receiverChrome(Color(0xFF9AAFBF))
private val Panel: Color
    @Composable get() = receiverSurface(Color(0xFF202F3D))

@Composable
internal fun RdsInformation(state: RdsState, running: Boolean, onDetails: (() -> Unit)? = null) {
    var expanded by remember { mutableStateOf(false) }
    val station = state.station
    Surface(
        color = Panel,
        shape = RoundedCornerShape(8.dp),
        modifier = Modifier.fillMaxWidth().clickable { expanded = !expanded },
    ) {
        Column(
            Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                "RDS · ${if(!running) "Start WFM" else station?.ps?.takeIf {it.isNotBlank()} ?: state.status} ${if(expanded) "▴" else "▾"}",
                color = if (state.locked) Cyan else Muted,
                fontSize = 11.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            station
                ?.radioText
                ?.takeIf { it.isNotBlank() }
                ?.let {
                    Text(
                        it,
                        color = Color.White,
                        fontSize = 11.sp,
                        maxLines = if (expanded) 4 else 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            if (expanded) {
                onDetails?.let {
                    TextButton(onClick = it, contentPadding = PaddingValues(0.dp)) {
                        Text("RDS details ›", fontSize = 11.sp)
                    }
                }
                Text(
                    "PI ${station?.pi?.let {"%04X".format(Locale.US,it)} ?: "—"} · PTY ${station?.pty ?: "—"} · ${state.status}",
                    color = Muted,
                    fontSize = 10.sp,
                )
                fun flag(v: Boolean?) =
                    when (v) {
                        true -> "yes"
                        false -> "no"
                        null -> "—"
                    }
                Text(
                    "TP ${flag(station?.tp)} · TA ${flag(station?.ta)}",
                    color = Muted,
                    fontSize = 10.sp,
                )
                Text(
                    "MPX ${state.mpxFrames/256000}s · Bits ${state.recoveredBits} · Valid ${state.groups} · Bad ${state.invalidBlocks} · Drop ${state.overflows}",
                    color = Muted,
                    fontSize = 10.sp,
                )
                Text(
                    "57 kHz ${state.rdsLevelDb?.let { "%.1f".format(Locale.US,it) } ?: "—"} dB · Sync ${state.timingAcquisitions} · Reject ${state.rejectedWindows}",
                    color = Muted,
                    fontSize = 10.sp,
                )
            }
        }
    }
}
