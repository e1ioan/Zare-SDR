package dev.carpathian.sdr

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import dev.carpathian.sdr.core.StationPreset
import java.util.Locale

/**
 * Wider adaptive utility panel. Header stays reachable; only content scrolls. Flow rows below wrap
 * whole controls rather than squeezing labels into vertical letters.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ReceiverPanel(
    title: String,
    fullscreen: Boolean,
    onDismiss: () -> Unit,
    scrollable: Boolean = true,
    fullWindow: Boolean = false,
    dismissLabel: String = "Close",
    header: (@Composable () -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    if (title == "Display levels" || title == "Display colors" || title == FAVORITES_SCAN_PANEL) {
        ModalBottomSheet(
            onDismissRequest = onDismiss,
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        ) {
            LiveImageLayerAnchor()
            KeepScreenOnWhileLive()
            Column(
                Modifier.fillMaxWidth()
                    .heightIn(max = 320.dp)
                    .verticalScroll(rememberScrollState())
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row {
                    Text(
                        if (title == FAVORITES_SCAN_PANEL) title else "Display",
                        Modifier.weight(1f),
                    )
                    TextButton(onClick = onDismiss) { Text("Close") }
                }
                content()
            }
        }
        return
    }
    Dialog(
        onDismissRequest = onDismiss,
        properties =
            DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        LiveImageLayerAnchor()
        KeepScreenOnWhileLive()
        val window = (LocalView.current.parent as? DialogWindowProvider)?.window
        val panelColor = receiverSurface(Color(0xFF172531))
        DisposableEffect(window, fullscreen, fullWindow, panelColor) {
            window?.let {
                if (fullWindow) configureDecoderWindow(it, panelColor.toArgb())
                val bars = WindowCompat.getInsetsController(it, it.decorView)
                bars.systemBarsBehavior =
                    WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                bars.hide(WindowInsetsCompat.Type.statusBars())
                if (fullscreen) bars.hide(WindowInsetsCompat.Type.navigationBars())
                else bars.show(WindowInsetsCompat.Type.navigationBars())
            }
            onDispose {}
        }
        BoxWithConstraints(
            Modifier.fillMaxSize()
                .then(
                    if (fullWindow) Modifier.background(receiverSurface(Color(0xFF172531)))
                    else Modifier
                )
                .safeDrawingPadding()
                .imePadding()
                .padding(if (fullWindow) 0.dp else 12.dp),
            contentAlignment = Alignment.Center,
        ) {
            Surface(
                if (fullWindow) Modifier.fillMaxSize()
                else
                    Modifier.widthIn(max = 680.dp).fillMaxWidth().heightIn(max = maxHeight * 0.94f),
                shape = RoundedCornerShape(if (fullWindow) 0.dp else 20.dp),
                color = receiverSurface(Color(0xFF172531)),
            ) {
                Column {
                    if (header != null) header()
                    else
                        Row(
                            Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                title,
                                Modifier.weight(1f),
                                style = MaterialTheme.typography.titleLarge,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            TextButton(onClick = onDismiss) { Text(dismissLabel, maxLines = 1) }
                        }
                    HorizontalDivider()
                    Column(
                        Modifier.weight(1f, fill = !scrollable)
                            .then(
                                if (scrollable) Modifier.verticalScroll(rememberScrollState())
                                else Modifier
                            )
                            .padding(if (fullWindow) 8.dp else 16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                        content = content,
                    )
                }
            }
        }
    }
}

@Composable
internal fun StationCard(
    station: StationPreset,
    enabled: Boolean,
    onRecall: () -> Unit,
    onRename: () -> Unit,
    onUpdate: () -> Unit,
    onDelete: () -> Unit,
) {
    var menu by remember { mutableStateOf(false) }
    Surface(
        Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        color = receiverSurface(Color(0xFF203443)),
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(station.name, style = MaterialTheme.typography.titleMedium)
            Text(
                "%.6f MHz · %s"
                    .format(Locale.US, station.radio.frequencyHz / 1e6, station.receiver.mode),
                fontSize = 12.sp,
            )
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "%.3f MS/s".format(Locale.US, station.radio.sampleRate / 1e6),
                    Modifier.weight(1f),
                    fontSize = 11.sp,
                )
                FilledTonalButton(
                    onClick = onRecall,
                    enabled = enabled,
                    contentPadding = PaddingValues(horizontal = 14.dp),
                ) {
                    Text("Recall", maxLines = 1)
                }
                Box {
                    TextButton(
                        onClick = { menu = true },
                        contentPadding = PaddingValues(horizontal = 10.dp),
                    ) {
                        Text("⋮", fontSize = 22.sp)
                    }
                    DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                        DropdownMenuItem(
                            text = { Text("Rename") },
                            onClick = {
                                menu = false
                                onRename()
                            },
                        )
                        DropdownMenuItem(
                            text = { Text("Update from receiver") },
                            onClick = {
                                menu = false
                                onUpdate()
                            },
                            enabled = enabled,
                        )
                        DropdownMenuItem(
                            text = { Text("Delete") },
                            onClick = {
                                menu = false
                                onDelete()
                            },
                        )
                    }
                }
            }
        }
    }
}
