package dev.carpathian.sdr

import android.graphics.Bitmap
import android.view.ViewGroup
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.carpathian.sdr.core.decoders.Disposition
import dev.carpathian.sdr.core.decoders.ImageSnapshot
import dev.carpathian.sdr.core.decoders.SstvMode
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Shared non-modal geometry and full-screen shell; owners supply image, header and actions. */
@Composable
internal fun LiveImagePopup(
    window: DecoderWindow,
    enabled: Boolean,
    hasImage: Boolean,
    onMinimize: () -> Unit,
    onShow: () -> Unit,
    content: @Composable ColumnScope.(Boolean, Boolean, androidx.compose.ui.unit.Dp) -> Unit,
    indicator: @Composable RowScope.() -> Unit,
) {
    val shown = window == DecoderWindow.WINDOW || window == DecoderWindow.MAXIMIZED
    BackHandler(enabled = shown) { onMinimize() }
    if (window == DecoderWindow.DISMISSED || (!shown && !enabled && !hasImage)) return
    if (window == DecoderWindow.MAXIMIZED) {
        LiveImageWindow(true, onMinimize) {
            BoxWithConstraints(Modifier.fillMaxSize()) {
                val popupLandscape = maxWidth > maxHeight
                val popupHeight = maxHeight
                LiveImageCard(Modifier.fillMaxSize(), true) {
                    content(popupLandscape, true, popupHeight)
                }
            }
        }
        return
    }
    val area = LocalWindowInfo.current.containerSize
    val density = LocalDensity.current
    val width = with(density) { area.width.toDp() }
    val height = with(density) { area.height.toDp() }
    val landscape = width > height
    val cardWidth =
        if (landscape) (width * .48f).coerceAtMost(560.dp) else (width - 16.dp).coerceAtMost(560.dp)
    val cardHeight =
        if (landscape) (height - 16.dp).coerceAtMost(580.dp)
        else (height * .62f).coerceAtMost(620.dp)
    var moved by rememberSaveable(area.width, area.height, shown) { mutableStateOf(false) }
    var x by rememberSaveable(area.width, area.height, shown) { mutableIntStateOf(0) }
    var y by rememberSaveable(area.width, area.height, shown) { mutableIntStateOf(0) }
    val measured = remember { LiveImagePlacement() }
    val margin = with(density) { 8.dp.roundToPx() }
    val bottom =
        with(density) {
            (if (shown) {
                    if (landscape) 0.dp else 64.dp
                } else if (landscape) 64.dp else 144.dp)
                .roundToPx()
        }
    val position =
        remember(moved, x, y, landscape, shown, margin, bottom) {
            object : PopupPositionProvider {
                override fun calculatePosition(
                    anchorBounds: IntRect,
                    windowSize: IntSize,
                    layoutDirection: LayoutDirection,
                    popupContentSize: IntSize,
                ): IntOffset {
                    measured.window = windowSize
                    measured.content = popupContentSize
                    val desired =
                        if (moved) IntOffset(x, y)
                        else
                            IntOffset(
                                if (landscape || !shown)
                                    windowSize.width - popupContentSize.width - margin
                                else (windowSize.width - popupContentSize.width) / 2,
                                if (landscape && shown)
                                    (windowSize.height - popupContentSize.height) / 2
                                else windowSize.height - popupContentSize.height - margin - bottom,
                            )
                    return clampLiveImagePosition(desired, windowSize, popupContentSize, margin)
                        .also { measured.position = it }
                }
            }
        }
    val parentView = LocalLiveImageParentView.current ?: LocalView.current
    key(parentView) {
        CompositionLocalProvider(LocalView provides parentView) {
            Popup(
                popupPositionProvider = position,
                properties =
                    PopupProperties(
                        focusable = false,
                        dismissOnBackPress = false,
                        dismissOnClickOutside = false,
                    ),
            ) {
                if (shown) {
                    LiveImageCard(
                        Modifier.width(cardWidth).height(cardHeight).testTag("live-image-window"),
                        false,
                    ) {
                        Box(
                            Modifier.fillMaxWidth()
                                .height(28.dp)
                                .semantics {
                                    contentDescription = "Drag to move live image window"
                                    customActions =
                                        listOf(
                                            CustomAccessibilityAction("Reset window position") {
                                                moved = false
                                                true
                                            }
                                        )
                                }
                                .pointerInput(area) {
                                    detectDragGestures { change, delta ->
                                        change.consume()
                                        val next =
                                            clampLiveImagePosition(
                                                measured.position +
                                                    IntOffset(
                                                        delta.x.roundToInt(),
                                                        delta.y.roundToInt(),
                                                    ),
                                                measured.window,
                                                measured.content,
                                                margin,
                                            )
                                        x = next.x
                                        y = next.y
                                        moved = true
                                    }
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            Box(
                                Modifier.width(36.dp)
                                    .height(4.dp)
                                    .background(
                                        MaterialTheme.colorScheme.outline,
                                        RoundedCornerShape(2.dp),
                                    )
                            )
                        }
                        content(landscape, false, cardHeight)
                    }
                } else {
                    Card(
                        onClick = onShow,
                        modifier = Modifier.widthIn(max = 300.dp).testTag("live-image-indicator"),
                        colors =
                            CardDefaults.cardColors(
                                containerColor = receiverSurface(Color(0xFF25394B))
                            ),
                        border =
                            androidx.compose.foundation.BorderStroke(
                                1.dp,
                                MaterialTheme.colorScheme.primary,
                            ),
                    ) {
                        Row(
                            Modifier.padding(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            content = indicator,
                        )
                    }
                }
            }
        }
    }
}

private class LiveImagePlacement {
    var window = IntSize.Zero
    var content = IntSize.Zero
    var position = IntOffset.Zero
}

internal fun clampLiveImagePosition(
    position: IntOffset,
    window: IntSize,
    content: IntSize,
    margin: Int,
): IntOffset {
    val left = margin.coerceAtMost(((window.width - content.width) / 2).coerceAtLeast(0))
    val top = margin.coerceAtMost(((window.height - content.height) / 2).coerceAtLeast(0))
    return IntOffset(
        position.x.coerceIn(left, (window.width - content.width - left).coerceAtLeast(left)),
        position.y.coerceIn(top, (window.height - content.height - top).coerceAtLeast(top)),
    )
}

@Composable
private fun LiveImageCard(
    modifier: Modifier,
    maximized: Boolean,
    content: @Composable ColumnScope.() -> Unit,
) {
    Card(
        modifier.pointerInput(Unit) { detectTapGestures(onTap = {}) },
        shape = RoundedCornerShape(if (maximized) 0.dp else 18.dp),
        colors = CardDefaults.cardColors(containerColor = receiverSurface(Color(0xFF25394B))),
        border = androidx.compose.foundation.BorderStroke(1.dp, receiverChrome(Color(0xFF6B9BA8))),
        elevation = CardDefaults.cardElevation(10.dp),
    ) {
        Column(
            Modifier.fillMaxSize()
                .then(if (maximized) Modifier.safeDrawingPadding() else Modifier)
                .padding(if (maximized) 8.dp else 12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
            content = content,
        )
    }
}

@Composable
internal fun LiveImageWindow(
    maximized: Boolean,
    minimize: () -> Unit,
    content: @Composable () -> Unit,
) {
    if (maximized) {
        Dialog(
            onDismissRequest = minimize,
            properties =
                DialogProperties(
                    usePlatformDefaultWidth = false,
                    decorFitsSystemWindows = false,
                    dismissOnClickOutside = false,
                ),
        ) {
            KeepScreenOnWhileLive()
            val view = LocalView.current
            SideEffect {
                val window = (view.parent as? DialogWindowProvider)?.window
                if (window != null) {
                    window.setLayout(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT,
                    )
                    WindowCompat.getInsetsController(window, view).apply {
                        systemBarsBehavior =
                            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                        hide(WindowInsetsCompat.Type.systemBars())
                    }
                }
            }
            content()
        }
    } else content()
}

/** Identical title and window controls for both live-image decoders. */
@Composable
internal fun LiveImagePopupHeader(
    name: String,
    detail: String,
    landscape: Boolean,
    maximized: Boolean,
    enabled: Boolean,
    onEnabled: (Boolean) -> Unit,
    onMinimize: () -> Unit,
    onMaximize: () -> Unit,
    onDismiss: () -> Unit,
) {
    if (landscape)
        DecoderToolbar(
            name,
            onMinimize,
            backDescription = "Minimize ${name} window",
            status = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        detail,
                        Modifier.weight(1f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Switch(
                        enabled,
                        onCheckedChange = { RadioService.radio.userCommands.run { onEnabled(it) } },
                        enabled = radioControlsUnlocked(),
                        modifier =
                            Modifier.semantics { contentDescription = "Enable ${name} decoder" },
                    )
                }
            },
            actions = {
                IconButton(
                    onClick = onMaximize,
                    modifier =
                        Modifier.semantics {
                            contentDescription =
                                if (maximized) "Restore ${name} window size"
                                else "Maximize ${name} window"
                        },
                ) {
                    Text(if (maximized) "▣" else "□", fontSize = 22.sp)
                }
                IconButton(
                    onClick = onDismiss,
                    modifier =
                        Modifier.semantics {
                            contentDescription = "Close ${name} window; decoding continues"
                        },
                ) {
                    Text("×", fontSize = 22.sp)
                }
            },
        )
    else {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                "${name} · ${detail}",
                Modifier.weight(1f),
                style = MaterialTheme.typography.titleMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            IconButton(
                onClick = onMinimize,
                modifier =
                    Modifier.size(40.dp).semantics {
                        contentDescription = "Minimize ${name} window"
                    },
            ) {
                Text("−", fontSize = 22.sp)
            }
            IconButton(
                onClick = onMaximize,
                modifier =
                    Modifier.size(40.dp).semantics {
                        contentDescription =
                            if (maximized) "Restore ${name} window size"
                            else "Maximize ${name} window"
                    },
            ) {
                Text(if (maximized) "▣" else "□", fontSize = 22.sp)
            }
            IconButton(
                onClick = onDismiss,
                modifier =
                    Modifier.size(40.dp).semantics {
                        contentDescription = "Close ${name} window; decoding continues"
                    },
            ) {
                Text("×", fontSize = 22.sp)
            }
        }
    }
}

/** Shared image sizing, portrait footer and landscape full-screen arrangement. */
@Composable
internal fun ColumnScope.LiveImagePopupBody(
    landscape: Boolean,
    maximized: Boolean,
    height: androidx.compose.ui.unit.Dp,
    imageContent: @Composable (Modifier) -> Unit,
    controls: @Composable () -> Unit,
    resultControls: @Composable ColumnScope.() -> Unit,
) {
    if (landscape && maximized)
        DecoderLandscapeBody(Modifier.weight(1f), results = imageContent) {
            Column(
                Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                controls()
                resultControls()
            }
        }
    else {
        controls()
        imageContent(Modifier.weight(1f).fillMaxWidth())
        Column(Modifier.heightIn(max = height * .4f).verticalScroll(rememberScrollState())) {
            resultControls()
        }
    }
}
