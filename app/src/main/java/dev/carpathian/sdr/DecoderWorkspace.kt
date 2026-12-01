package dev.carpathian.sdr

import android.content.res.Configuration
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

/** Presentation only. The service retains decoder ownership when this workspace closes. */
@Composable
internal fun DecoderWorkspace(
    title: String,
    fullscreen: Boolean,
    onDismiss: () -> Unit,
    actions: @Composable RowScope.() -> Unit,
    status: (@Composable () -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    ReceiverPanel(
        title,
        fullscreen,
        onDismiss,
        scrollable = false,
        fullWindow = true,
        header = {
            DecoderToolbar(
                title,
                onDismiss,
                status = if (decoderLandscape()) status else null,
                actions = actions,
            )
        },
        content = {
            if (!decoderLandscape()) status?.invoke()
            content()
        },
    )
}

@Composable
internal fun decoderLandscape() =
    LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE

@Composable
internal fun DecoderToolbar(
    title: String,
    onBack: () -> Unit,
    status: (@Composable () -> Unit)? = null,
    backDescription: String = "Back",
    actions: @Composable RowScope.() -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 56.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(
            onClick = onBack,
            modifier = Modifier.semantics { contentDescription = backDescription },
        ) {
            Icon(painterResource(R.drawable.ic_decoder_back), contentDescription = null)
        }
        Text(
            title,
            if (status == null) Modifier.weight(1f) else Modifier.widthIn(max = 112.dp),
            style = MaterialTheme.typography.titleLarge,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (status != null) {
            VerticalDivider(Modifier.height(32.dp).padding(horizontal = 8.dp))
            Box(Modifier.weight(1f)) { status() }
        }
        actions()
    }
}

/** Results fill the left pane; the right pane owns its summary and local controls. */
@Composable
internal fun DecoderLandscapeBody(
    modifier: Modifier = Modifier,
    results: @Composable (Modifier) -> Unit,
    inspector: @Composable ColumnScope.() -> Unit,
) {
    Row(modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        results(Modifier.weight(1f).fillMaxHeight())
        VerticalDivider(Modifier.fillMaxHeight())
        Column(
            Modifier.weight(1f).fillMaxHeight(),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            content = inspector,
        )
    }
}

@Composable
internal fun DecoderStatus(status: String, enabled: Boolean, onEnabled: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(
            status,
            Modifier.weight(1f).padding(horizontal = 8.dp),
            style = MaterialTheme.typography.bodyMedium,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        Switch(
            enabled,
            onCheckedChange = onEnabled,
            enabled = radioControlsUnlocked(),
            modifier = Modifier.semantics { contentDescription = "Enable decoder" },
        )
    }
}

@Composable
internal fun ExternalVoiceAvailabilityNotice(protocol: String? = null) {
    if (
        BuildConfig.DMR_VOICE_ENABLED ||
            ExternalVoiceCodec.connected.collectAsStateWithLifecycle().value
    )
        return
    Text(
        if (protocol != null) "$protocol voice unavailable · Calls, messages and positions enabled"
        else
            "DMR and YSF voice playback is unavailable. The required voice codec library is excluded " +
                "from this distribution due to licensing considerations.\n\n" +
                "Calls, IDs, positions and messages remain available.\n\n" +
                "Project documentation and source code: github.com/e1ioan/Zare-SDR",
        style = MaterialTheme.typography.bodySmall,
    )
}

@Composable
internal fun DecoderTabs(
    labels: List<String>,
    selected: Int,
    badges: List<Int> = emptyList(),
    enabled: List<Boolean> = emptyList(),
    onSelect: (Int) -> Unit,
) {
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
        labels.forEachIndexed { index, label ->
            val selectedTab = selected == index
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                TextButton(
                    onClick = { onSelect(index) },
                    enabled = enabled.getOrElse(index) { true },
                    modifier =
                        Modifier.semantics {
                            this.selected = selectedTab
                            role = Role.Tab
                        },
                ) {
                    BadgedBox(
                        badge = {
                            val count = badges.getOrElse(index) { 0 }
                            if (count > 0)
                                Badge {
                                    Text(
                                        if (count > 99) "99+" else count.toString(),
                                        Modifier.semantics {
                                            contentDescription = "$count new ${label.lowercase()}"
                                        },
                                    )
                                }
                        }
                    ) {
                        Text(
                            label,
                            color =
                                if (selected == index) MaterialTheme.colorScheme.primary
                                else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                if (selected == index)
                    HorizontalDivider(
                        Modifier.width(64.dp),
                        thickness = 3.dp,
                        color = MaterialTheme.colorScheme.primary,
                    )
            }
        }
    }
}
