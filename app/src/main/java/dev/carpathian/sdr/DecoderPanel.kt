package dev.carpathian.sdr

import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.carpathian.sdr.core.decoders.Disposition
import dev.carpathian.sdr.core.decoders.ImageSnapshot
import dev.carpathian.sdr.core.decoders.SstvMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Mounted once in the top main-app window. The floating popup has no modal scrim or full-screen
 * input handler; areas outside its card remain usable. Service state owns visibility and decoding,
 * so tab changes/minimize/rotation do not stop PCM.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SstvDecoderOverlay(
    coordinator: DecoderCoordinator,
    store: DecodedStore,
    onEnabled: (Boolean) -> Unit = coordinator::setEnabled,
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    LaunchedEffect(coordinator) { coordinator.recording.configure(context) }
    val view by coordinator.state.collectAsStateWithLifecycle()
    val visible = view.visibleImage
    val recoveryStatus =
        when {
            !view.enabled -> "SSTV stopped · recovered image retained"
            view.status.startsWith("Decoder") || view.status.startsWith("Source ended") ->
                view.status
            else ->
                "Continuous decoding · ${visible?.frame?.mode ?: view.mode.label} · alignment unknown"
        }
    val titleMode =
        if (view.liveScope) visible?.frame?.mode ?: view.mode.label
        else view.detectedMode.ifBlank { visible?.frame?.mode ?: view.mode.label }
    var modeMenu by remember { mutableStateOf(false) }
    val shown = view.window == DecoderWindow.WINDOW || view.window == DecoderWindow.MAXIMIZED
    var saving by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    if (view.window == DecoderWindow.DISMISSED || (!shown && !view.enabled && view.image == null))
        return
    LiveImagePopup(
        view.window,
        view.enabled,
        view.image != null,
        coordinator::minimizeWindow,
        coordinator::showWindow,
        content = { landscape, maximized, height ->
            val imageContent: @Composable (Modifier) -> Unit = { imageModifier ->
                Box(
                    imageModifier.background(
                        receiverChrome(Color(0xFF08121D)),
                        RoundedCornerShape(8.dp),
                    ),
                    contentAlignment = Alignment.Center,
                ) {
                    val image = visible
                    if (image != null)
                        SstvImage(image.frame, Modifier.fillMaxSize(), view.liveScope)
                    else
                        Text(
                            if (view.detectedMode.isNotBlank())
                                "Signal detected\nWaiting for image lines…"
                            else "Listening for SSTV · use Live scope for weak signals",
                            Modifier.padding(16.dp),
                            color = receiverChrome(Color(0xFFADC4D1)),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                }
            }
            val modeControls: @Composable () -> Unit = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box {
                        TextButton(onClick = { modeMenu = true }) {
                            Text("Mode: ${view.mode.label} ▾")
                        }
                        DropdownMenu(expanded = modeMenu, onDismissRequest = { modeMenu = false }) {
                            SstvMode.entries.forEach { mode ->
                                DropdownMenuItem(
                                    text = { Text(mode.label) },
                                    onClick = {
                                        modeMenu = false
                                        RadioService.radio.userCommands.run {
                                            RadioService.satellites.disarm("SSTV mode changed")
                                            coordinator.selectMode(mode)
                                        }
                                    },
                                )
                            }
                        }
                    }
                    if (!landscape || !maximized)
                        TextButton(
                            onClick = { coordinator.showScope(!view.liveScope) },
                            enabled = !view.liveScope || view.image != null,
                        ) {
                            Text(if (view.liveScope) "Show image" else "Continuous")
                        }
                }
                if (view.visibleOrigin.isNotBlank())
                    Text(
                        view.visibleOrigin,
                        fontSize = 11.sp,
                        color = receiverChrome(Color(0xFFADC4D1)),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                if (landscape && maximized)
                    DecoderTabs(
                        listOf("Image", "Continuous"),
                        if (view.liveScope) 1 else 0,
                        enabled = listOf(view.image != null, true),
                    ) { index ->
                        coordinator.showScope(index == 1)
                    }
            }
            val resultControls: @Composable ColumnScope.() -> Unit = {
                SstvRecordingControls(coordinator.recording, view.enabled)
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        if (view.liveScope) recoveryStatus else view.status,
                        Modifier.weight(1f),
                        fontSize = 12.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    view.progress
                        ?.takeUnless { view.liveScope }
                        ?.let {
                            Text(
                                "${(it.coerceIn(0f,1f)*100).toInt()}%",
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                }
                view.progress
                    ?.takeUnless { view.liveScope }
                    ?.let {
                        LinearProgressIndicator(
                            progress = { it.coerceIn(0f, 1f) },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                if (
                    !view.liveScope &&
                        (view.image?.disposition == Disposition.PARTIAL ||
                            view.image?.disposition == Disposition.CANCELLED)
                )
                    Text(
                        "Incomplete image · ${view.image?.frame?.rows} decoded rows",
                        fontSize = 11.sp,
                        color = receiverChrome(Color(0xFFFFCD83)),
                    )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(0.dp),
                ) {
                    TextButton(
                        onClick = {
                            val snapshot = view
                            saving = true
                            scope.launch {
                                try {
                                    coordinator.saved(store.save(snapshot), snapshot.detectionId)
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    coordinator.saved(
                                        "Cannot save: ${e.message}",
                                        snapshot.detectionId,
                                    )
                                } finally {
                                    saving = false
                                }
                            }
                        },
                        enabled = !saving && (visible?.frame?.rows ?: 0) > 0,
                    ) {
                        Text(
                            if (saving) "Saving…"
                            else if (view.liveScope) "Save scope" else "Save image"
                        )
                    }
                    if (!landscape)
                        TextButton(
                            enabled = radioControlsUnlocked(),
                            onClick = {
                                RadioService.radio.userCommands.run { onEnabled(!view.enabled) }
                            },
                        ) {
                            Text(if (view.enabled) "Stop" else "Listen")
                        }
                    TextButton(onClick = coordinator::dismissWindow) { Text("Close") }
                }
                if (view.saved.isNotBlank())
                    Text(
                        view.saved,
                        fontSize = 11.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                if (view.dropped > 0 || view.evicted > 0)
                    Text(
                        "Dropped ${view.dropped} blocks · ${view.evicted} images evicted",
                        fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.error,
                    )
            }
            LiveImagePopupHeader(
                "SSTV",
                titleMode,
                landscape,
                maximized,
                view.enabled,
                onEnabled,
                coordinator::minimizeWindow,
                coordinator::maximizeWindow,
                coordinator::dismissWindow,
            )
            LiveImagePopupBody(
                landscape,
                maximized,
                height,
                imageContent,
                modeControls,
                resultControls,
            )
        },
        indicator = {
            visible?.let { SstvImage(it.frame, Modifier.size(48.dp, 38.dp), view.liveScope) }
            Column(Modifier.weight(1f, false)) {
                Text(
                    "SSTV · ${titleMode}",
                    color = MaterialTheme.colorScheme.primary,
                    fontSize = 12.sp,
                )
                Text(
                    visible?.let {
                        if (view.liveScope) "Recovery scope · tap to show"
                        else "${it.frame.rows}/${it.frame.height} rows · tap to show"
                    } ?: "${view.status} · tap to show",
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            IconButton(
                onClick = coordinator::dismissWindow,
                modifier =
                    Modifier.size(36.dp).semantics { contentDescription = "Dismiss SSTV indicator" },
            ) {
                Text("×", fontSize = 20.sp)
            }
        },
    )
}

@Composable
private fun SstvImage(frame: ImageSnapshot, modifier: Modifier, recovery: Boolean = false) {
    // Pixel copying/bitmap construction are off the UI/source threads. No early
    // recycle: Compose's render thread may still be using the previous snapshot.
    val bitmap by
        produceState<ImageBitmap?>(initialValue = null, key1 = frame) {
            value =
                withContext(Dispatchers.Default) {
                    Bitmap.createBitmap(
                            frame.copyPixels(),
                            frame.width,
                            frame.height,
                            Bitmap.Config.ARGB_8888,
                        )
                        .asImageBitmap()
                }
        }
    Box(modifier.clipToBounds(), contentAlignment = Alignment.Center) {
        bitmap?.let {
            Image(
                it,
                if (recovery) "${frame.mode}, rolling recovery scope; frame alignment unknown"
                else "${frame.mode}, ${frame.rows} of ${frame.height} rows decoded",
                Modifier.fillMaxSize(),
                // Uniform scale from WIDTH, anchored to the newest (bottom) history.
                // Taller viewports expose older rows instead of hiding the signal's sides.
                contentScale = if (recovery) SstvScopeViewport.scale else ContentScale.Fit,
                alignment = if (recovery) SstvScopeViewport.alignment else Alignment.Center,
            )
        }
    }
}
