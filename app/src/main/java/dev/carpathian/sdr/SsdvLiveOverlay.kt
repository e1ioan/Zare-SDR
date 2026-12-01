package dev.carpathian.sdr

import android.content.Intent
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.io.File
import java.util.UUID
import kotlinx.coroutines.*

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SsdvLiveOverlay(onLibrary: () -> Unit, onEnabled: (Boolean) -> Unit) {
    val host = BalloonRuntime.host
    val view by host.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    var savedNote by remember { mutableStateOf(false) }
    LaunchedEffect(view.savedAt) {
        savedNote = view.savedAt > 0
        delay(5000)
        savedNote = false
    }
    if (view.liveKey.isBlank()) return
    fun action(share: Boolean) {
        val snapshot = host.snapshotForAction() ?: return
        busy = true
        scope.launch {
            try {
                if (share) {
                    val file =
                        withContext(Dispatchers.IO) {
                            val dir = File(context.cacheDir, "live-images").apply { mkdirs() }
                            dir.listFiles()
                                ?.filter {
                                    System.currentTimeMillis() - it.lastModified() > 86400000
                                }
                                ?.forEach { it.delete() }
                            File(
                                    dir,
                                    "SSDV-${if(snapshot.complete)"complete" else "partial"}-${UUID.randomUUID()}.jpg",
                                )
                                .apply { writeBytes(snapshot.jpeg) }
                        }
                    val uri =
                        FileProvider.getUriForFile(
                            context,
                            "${context.packageName}.liveimages",
                            file,
                        )
                    context.startActivity(
                        Intent.createChooser(
                            Intent(Intent.ACTION_SEND)
                                .setType("image/jpeg")
                                .putExtra(Intent.EXTRA_STREAM, uri)
                                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION),
                            "Share SSDV image",
                        )
                    )
                } else {
                    val id = UUID.randomUUID().toString()
                    DecodedStore.get(context).saveBalloon(id, snapshot.jpeg, snapshot.metadata) {
                        true
                    }
                    message =
                        if (snapshot.complete) "Saved complete image" else "Saved partial snapshot"
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                message = "${if(share)"Share" else "Save"} failed: ${e.message}"
            } finally {
                busy = false
            }
        }
    }
    LiveImagePopup(
        view.window,
        view.enabled,
        view.image != null,
        host::minimizeWindow,
        host::showWindow,
        content = { landscape, maximized, height ->
            LiveImagePopupHeader(
                "SSDV",
                view.liveTransport,
                landscape,
                maximized,
                view.enabled,
                onEnabled,
                host::minimizeWindow,
                host::maximizeWindow,
                host::dismissWindow,
            )
            val imageContent: @Composable (Modifier) -> Unit = { modifier ->
                Box(
                    modifier.background(
                        receiverChrome(Color(0xFF08121D)),
                        RoundedCornerShape(8.dp),
                    ),
                    contentAlignment = Alignment.Center,
                ) {
                    view.image?.let {
                        Image(
                            it.asImageBitmap(),
                            view.imageLabel,
                            Modifier.fillMaxSize(),
                            contentScale = ContentScale.Fit,
                        )
                    }
                        ?: Text(
                            "Signal detected\nWaiting for image packets…",
                            Modifier.padding(16.dp),
                            color = receiverChrome(Color(0xFFADC4D1)),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                }
            }
            val controls: @Composable () -> Unit = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "Mode: ${view.liveTransport}",
                        Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                        color = MaterialTheme.colorScheme.primary,
                        style = MaterialTheme.typography.labelLarge,
                    )
                    TextButton(onClick = host::maximizeWindow, enabled = view.image != null) {
                        Text(if (maximized) "Restore image" else "Show image")
                    }
                }
                Text(
                    view.imageLabel,
                    fontSize = 11.sp,
                    color = receiverChrome(Color(0xFFADC4D1)),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            val results: @Composable ColumnScope.() -> Unit = {
                Text(view.status, fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(
                    "Images saved automatically · ${view.liveTransport}",
                    fontSize = 12.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (view.saveError.isNotBlank())
                    Text(view.saveError, fontSize = 11.sp, color = MaterialTheme.colorScheme.error)
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(0.dp),
                ) {
                    TextButton(enabled = !busy && view.image != null, onClick = { action(false) }) {
                        Text(if (busy) "Saving…" else "Save image")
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
                    TextButton(onClick = host::dismissWindow) { Text("Close") }
                    TextButton(enabled = !busy && view.image != null, onClick = { action(true) }) {
                        Text("Share")
                    }
                }
                if (savedNote)
                    TextButton(
                        onClick = {
                            host.minimizeWindow()
                            LiveImagePopupOwner.libraryImages.value = true
                            onLibrary()
                        }
                    ) {
                        Text("Saved ${view.savedImage} · Library")
                    }
                if (message.isNotBlank())
                    Text(message, fontSize = 11.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            LiveImagePopupBody(landscape, maximized, height, imageContent, controls, results)
        },
        indicator = {
            view.image?.let {
                Image(it.asImageBitmap(), view.imageLabel, Modifier.size(48.dp, 38.dp))
            }
            Column(Modifier.weight(1f, false)) {
                Text(
                    "SSDV · ${view.liveTransport}",
                    color = MaterialTheme.colorScheme.primary,
                    fontSize = 12.sp,
                )
                Text(
                    "${view.imageLabel} · tap to show",
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            IconButton(
                onClick = host::dismissWindow,
                modifier =
                    Modifier.size(36.dp).semantics { contentDescription = "Dismiss SSDV indicator" },
            ) {
                Text("×", fontSize = 20.sp)
            }
        },
    )
}
