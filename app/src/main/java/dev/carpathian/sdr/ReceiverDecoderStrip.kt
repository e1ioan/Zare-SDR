package dev.carpathian.sdr

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Always reserves the same two text lines, including while no decoder is selected. */
@Composable
internal fun ReceiverDecoderStrip(
    activeDecoder: String?,
    status: String,
    showRds: Boolean,
    rds: RdsState,
    running: Boolean,
    onOpen: () -> Unit,
) {
    val height = with(LocalDensity.current) { 32.sp.toDp() } + 10.dp
    val accent = receiverChrome(Color(0xFF4DD3E4))
    val muted = receiverChrome(Color(0xFF9AAFBF))
    Box(Modifier.fillMaxWidth().height(height)) {
        if (activeDecoder != null || showRds) {
            val title =
                if (showRds) {
                    "RDS · ${if (!running) "Start WFM" else rds.station?.ps?.takeIf { it.isNotBlank() } ?: rds.status} ›"
                } else "${decoderLabel(activeDecoder!!)} ›"
            val detail =
                if (showRds) rds.station?.radioText?.takeIf { it.isNotBlank() } ?: rds.status
                else status
            Surface(
                onClick = onOpen,
                modifier = Modifier.fillMaxSize(),
                color = receiverSurface(Color(0xFF202F3D)),
                shape = RoundedCornerShape(8.dp),
            ) {
                Column(Modifier.padding(horizontal = 10.dp, vertical = 5.dp)) {
                    Text(
                        title,
                        color = if (showRds && !rds.locked) muted else accent,
                        fontSize = 12.sp,
                        lineHeight = 16.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        detail,
                        color = muted,
                        fontSize = 10.sp,
                        lineHeight = 16.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}
