package dev.carpathian.sdr

import androidx.compose.runtime.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.MutableStateFlow

/** Only one image popup is mounted, even when a stopped decoder retains an image. */
internal object LiveImagePopupOwner {
    val ssdv = MutableStateFlow(false)
    val libraryImages = MutableStateFlow(false)
}

@Composable
internal fun DecoderLiveImageOverlays(
    coordinator: DecoderCoordinator,
    store: DecodedStore,
    onEnabled: (Boolean) -> Unit,
    onLibrary: () -> Unit,
    onSsdvEnabled: (Boolean) -> Unit,
) {
    val ssdv by LiveImagePopupOwner.ssdv.collectAsStateWithLifecycle()
    if (ssdv) SsdvLiveOverlay(onLibrary, onSsdvEnabled)
    else SstvDecoderOverlay(coordinator, store, onEnabled)
}
