package dev.carpathian.sdr.channels

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.carpathian.sdr.*

internal val destinations = listOf("Radio", "Channels", "Satellites", "Library")

@Composable
internal fun AppTabs(selected: String, onSelect: (String) -> Unit) {
    HorizontalDivider(color = receiverChrome(androidx.compose.ui.graphics.Color(0xFF344957)))
    Row(Modifier.fillMaxWidth()) {
        destinations.forEach { tab ->
            TextButton(
                onClick = { onSelect(tab) },
                modifier = Modifier.weight(1f).padding(horizontal = 2.dp),
                colors =
                    ButtonDefaults.textButtonColors(
                        containerColor =
                            if (selected == tab)
                                MaterialTheme.colorScheme.primary.copy(alpha = .18f)
                            else androidx.compose.ui.graphics.Color.Transparent
                    ),
                shape = RoundedCornerShape(12.dp),
                contentPadding = PaddingValues(0.dp),
            ) {
                Text(
                    tab,
                    fontSize = 11.sp,
                    maxLines = 1,
                    color =
                        if (selected == tab) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
internal fun DestinationScreen(
    destination: String,
    live: Boolean,
    onSelect: (String) -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        Modifier.fillMaxSize()
            .windowInsetsPadding(
                WindowInsets.safeDrawing.only(
                    WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom
                )
            )
            .windowInsetsPadding(WindowInsets.captionBar)
    ) {
        CutoutTopBar(
            start = {
                Text(
                    "ZARE · $destination",
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    color = MaterialTheme.colorScheme.primary,
                    fontSize = 14.sp,
                )
            },
            end = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (live)
                        Text(
                            "● LIVE",
                            color = receiverChrome(androidx.compose.ui.graphics.Color(0xFF4DD3E4)),
                            fontWeight = androidx.compose.ui.text.font.FontWeight.ExtraBold,
                            fontSize = 13.sp,
                        )
                }
            },
        )
        Column(Modifier.weight(1f).padding(horizontal = 12.dp), content = content)
        AppTabs(destination, onSelect)
    }
}
