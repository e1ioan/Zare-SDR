package dev.carpathian.sdr

import android.view.ViewTreeObserver
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.dp
import androidx.core.view.ViewCompat
import dev.carpathian.sdr.core.*
import kotlin.math.roundToInt

private data class CameraInsets(val top: Int = 0, val bounds: List<CutoutBounds> = emptyList())

private data class WindowOrigin(val x: Int = 0, val y: Int = 0)

/**
 * Observe actual window bounds, including cutout simulation changes that keep the same inset
 * height. Do not replace Compose's window-insets listener.
 */
@Composable
internal fun CutoutTopBar(start: @Composable () -> Unit, end: @Composable () -> Unit) {
    val view = LocalView.current
    val density = LocalDensity.current
    val composeCutout = WindowInsets.displayCutout
    fun read(): CameraInsets {
        val cutout = ViewCompat.getRootWindowInsets(view)?.displayCutout ?: return CameraInsets()
        return CameraInsets(
            maxOf(cutout.safeInsetTop, cutout.waterfallInsets.top),
            cutout.boundingRects.map { CutoutBounds(it.left, it.top, it.right, it.bottom) },
        )
    }
    var camera by remember(view) { mutableStateOf(read()) }
    var origin by remember(view) { mutableStateOf(WindowOrigin()) }
    DisposableEffect(view) {
        val observer = view.viewTreeObserver
        val listener =
            ViewTreeObserver.OnPreDrawListener {
                val current = read()
                if (current != camera) camera = current
                true
            }
        observer.addOnPreDrawListener(listener)
        ViewCompat.requestApplyInsets(view)
        onDispose { if (observer.isAlive) observer.removeOnPreDrawListener(listener) }
    }
    val minHeight = with(density) { 48.dp.roundToPx() }
    val padding = with(density) { 16.dp.roundToPx() }
    val gap = with(density) { 12.dp.roundToPx() }
    val minSide = with(density) { 96.dp.roundToPx() }
    Layout(
        modifier =
            Modifier.fillMaxWidth().clipToBounds().onGloballyPositioned {
                val p = it.positionInWindow()
                val next = WindowOrigin(p.x.roundToInt(), p.y.roundToInt())
                if (origin != next) origin = next
            },
        content = {
            Box { start() }
            Box { end() }
        },
    ) { items, c ->
        val w = c.maxWidth
        val plan =
            CutoutHeaderGeometry.plan(
                w,
                maxOf(camera.top, composeCutout.getTop(density)),
                camera.bounds,
                origin.x,
                origin.y,
                minHeight,
                padding,
                gap,
                minSide,
            )
        val height = c.constrainHeight(plan.height)
        val rowTop = plan.rowTop.coerceAtMost(height)
        val rowHeight = minOf(plan.rowHeight, (height - rowTop).coerceAtLeast(0))
        val split = plan.placement == HeaderPlacement.BESIDE_CUTOUT
        val endMax = if (split) plan.end.width else plan.end.width / 2
        val trailing = items[1].measure(Constraints(maxWidth = endMax, maxHeight = rowHeight))
        val startMax =
            if (split) plan.start.width
            else (plan.start.width - trailing.width - gap).coerceAtLeast(0)
        val leading = items[0].measure(Constraints(maxWidth = startMax, maxHeight = rowHeight))
        layout(w, height) {
            // Absolute physical placement: camera rectangles aren't logical RTL coordinates.
            leading.place(plan.start.left, rowTop + (rowHeight - leading.height) / 2)
            trailing.place(
                plan.end.right - trailing.width,
                rowTop + (rowHeight - trailing.height) / 2,
            )
        }
    }
}
