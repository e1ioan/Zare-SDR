package dev.carpathian.sdr.channels

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import dev.carpathian.sdr.*
import dev.carpathian.sdr.core.*
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
internal fun RadioChannelControls(
    catalog: ChannelCatalog,
    zone: String?,
    label: String,
    channelName: String,
    canStep: Boolean,
    onZone: (String?) -> Unit,
    onStep: (Int) -> Unit,
    scanActive: Boolean = false,
    onScan: () -> Unit = {},
    hiddenSpectrumZones: Set<String> = emptySet(),
    onSpectrumZoneVisibility: (String, Boolean) -> Unit = { _, _ -> },
) {
    val unlocked = dev.carpathian.sdr.radioControlsUnlocked()
    var menu by remember { mutableStateOf(false) }
    CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides 32.dp) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 32.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.weight(.4f)) {
                TextButton(
                    onClick = { menu = true },
                    enabled = unlocked,
                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp),
                ) {
                    Text(
                        "$label ▾",
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        fontSize = 11.sp,
                    )
                }
                DropdownMenu(menu, onDismissRequest = { menu = false }) {
                    DropdownMenuItem(
                        text = { Text("All") },
                        onClick = {
                            onZone(null)
                            menu = false
                        },
                    )
                    DropdownMenuItem(
                        text = { Text("★ Favorites") },
                        onClick = {
                            onZone("favorites")
                            menu = false
                        },
                    )
                    catalog.zones.forEach { z ->
                        Row(
                            Modifier.widthIn(min = 196.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            DropdownMenuItem(
                                text = { Text(z.name) },
                                modifier = Modifier.weight(1f),
                                onClick = {
                                    onZone(z.id)
                                    menu = false
                                },
                            )
                            CompositionLocalProvider(
                                LocalMinimumInteractiveComponentSize provides 48.dp
                            ) {
                                Checkbox(
                                    checked = z.id !in hiddenSpectrumZones,
                                    onCheckedChange = { onSpectrumZoneVisibility(z.id, it) },
                                    modifier =
                                        Modifier.semantics {
                                            contentDescription = "Show ${z.name} on spectrum"
                                        },
                                )
                            }
                        }
                    }
                }
            }
            TextButton(
                onClick = { onStep(-1) },
                enabled = canStep && unlocked,
                contentPadding = PaddingValues(0.dp),
                modifier =
                    Modifier.width(44.dp).semantics { contentDescription = "Previous channel" },
            ) {
                Text("‹", fontSize = 22.sp)
            }
            Text(
                channelName,
                Modifier.weight(.6f),
                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurface,
            )
            TextButton(
                onClick = { onStep(1) },
                enabled = canStep && unlocked,
                contentPadding = PaddingValues(0.dp),
                modifier = Modifier.width(44.dp).semantics { contentDescription = "Next channel" },
            ) {
                Text("›", fontSize = 22.sp)
            }
            if (zone == "favorites") FavoriteScanShortcut(scanActive, onScan)
        }
    }
}
