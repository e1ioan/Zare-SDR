package dev.carpathian.sdr

import androidx.compose.ui.Alignment
import androidx.compose.ui.layout.ContentScale

/**
 * Full scan width at a uniform scale; resizing only changes history visible above the latest row.
 */
internal object SstvScopeViewport {
    val scale: ContentScale = ContentScale.FillWidth
    val alignment: Alignment = Alignment.BottomCenter
}
