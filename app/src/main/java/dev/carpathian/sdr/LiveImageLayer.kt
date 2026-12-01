package dev.carpathian.sdr

import android.view.View
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView

/** Presentation routing only. Decoder/source ownership stays in the service. */
internal class LiveImageLayers {
    var overlay by mutableStateOf<(@Composable () -> Unit)?>(null)
    private val windows = mutableStateListOf<Pair<Any, View>>()

    fun attach(token: Any, view: View) {
        if (windows.none { it.first === token }) windows.add(token to view)
    }

    fun detach(token: Any) {
        windows.removeAll { it.first === token }
    }

    val parentView: View?
        get() = windows.lastOrNull()?.second
}

internal val LocalLiveImageParentView = staticCompositionLocalOf<View?> { null }

private val LocalLiveImageLayers = staticCompositionLocalOf<LiveImageLayers?> { null }

@Composable
internal fun LiveImageRoot(
    modifier: Modifier,
    overlay: (@Composable () -> Unit)? = null,
    content: @Composable () -> Unit,
) {
    // One stable renderer; only the native popup attachment changes between app windows.
    val layers = remember { LiveImageLayers() }
    CompositionLocalProvider(LocalLiveImageLayers provides layers) {
        Surface(modifier) {
            if (overlay != null) LiveImageOverlayContent(overlay)
            content()
            CompositionLocalProvider(LocalLiveImageParentView provides layers.parentView) {
                layers.overlay?.invoke()
            }
        }
    }
}

@Composable
internal fun LiveImageOverlayContent(overlay: @Composable () -> Unit) {
    val layers = LocalLiveImageLayers.current ?: return
    val latest by rememberUpdatedState(overlay)
    val renderer = remember(layers) { @Composable { latest() } }
    DisposableEffect(layers, renderer) {
        layers.overlay = renderer
        onDispose { if (layers.overlay === renderer) layers.overlay = null }
    }
}

/** Call inside an app dialog/sheet, after its window is attached and has a valid token. */
@Composable
internal fun LiveImageLayerAnchor() {
    val layers = LocalLiveImageLayers.current ?: return
    val view = LocalView.current
    val token = remember(layers, view) { Any() }
    DisposableEffect(layers, view, token) {
        val listener =
            object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) {
                    layers.attach(token, view)
                }

                override fun onViewDetachedFromWindow(v: View) {
                    layers.detach(token)
                }
            }
        view.addOnAttachStateChangeListener(listener)
        if (view.isAttachedToWindow) layers.attach(token, view)
        onDispose {
            view.removeOnAttachStateChangeListener(listener)
            layers.detach(token)
        }
    }
}
