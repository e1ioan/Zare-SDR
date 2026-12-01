package dev.carpathian.sdr

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** One visual/action pattern for channels, zones, recordings and decoded assets. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun CollectionRow(
    title: String,
    subtitle: String,
    meta: String = "",
    selected: Boolean = false,
    highlighted: Boolean = false,
    focusToken: Int = 0,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)? = null,
    leading: @Composable () -> Unit = {},
    menuContent: @Composable ColumnScope.(() -> Unit) -> Unit,
) {
    var menu by remember { mutableStateOf(false) }
    val focus = remember { FocusRequester() }
    val bring = remember { BringIntoViewRequester() }
    LaunchedEffect(highlighted, focusToken) {
        if (highlighted) {
            withFrameNanos {}
            focus.requestFocus()
            bring.bringIntoView()
        }
    }
    val accent = selected || highlighted
    Surface(
        Modifier.fillMaxWidth().padding(vertical = 4.dp),
        shape = RoundedCornerShape(12.dp),
        color =
            if (accent) MaterialTheme.colorScheme.primaryContainer
            else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = .36f),
        border =
            BorderStroke(
                1.dp,
                if (accent) MaterialTheme.colorScheme.primary
                else MaterialTheme.colorScheme.outlineVariant.copy(alpha = .45f),
            ),
    ) {
        Row(
            Modifier.fillMaxWidth()
                .bringIntoViewRequester(bring)
                .focusRequester(focus)
                .focusable()
                .then(
                    if (onLongClick == null) Modifier.clickable(onClick = onClick)
                    else Modifier.combinedClickable(onClick = onClick, onLongClick = onLongClick)
                )
                .padding(start = 12.dp, end = 2.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            leading()
            Column(
                Modifier.weight(1f).padding(end = 6.dp),
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Text(
                    title,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    subtitle,
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (meta.isNotBlank())
                    Text(
                        meta,
                        fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.primary,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
            }
            Box {
                IconButton(
                    onClick = { menu = true },
                    modifier =
                        Modifier.size(44.dp).semantics { contentDescription = "Actions for $title" },
                ) {
                    Text("⋮", fontSize = 23.sp)
                }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    menuContent { menu = false }
                }
            }
        }
    }
}
