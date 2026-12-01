package dev.carpathian.sdr

import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable

internal data class DecoderMenuGroup(val label: String, val ids: List<String>)

internal val digitalVoiceDecoders = listOf("DMR", "M17", "YSF", "DSTAR")

internal val decoderMenuGroups =
    listOf(
        DecoderMenuGroup("Broadcast", listOf("RDS")),
        DecoderMenuGroup("Aviation", listOf("ADSB", "ACARS")),
        DecoderMenuGroup("Marine", listOf("AIS")),
        DecoderMenuGroup("Amateur", listOf("APRS", "SSTV")),
        DecoderMenuGroup("Digital voice", digitalVoiceDecoders),
        DecoderMenuGroup("Sensors and telemetry", listOf("RS41", "ISM", "BALLOON")),
    )

@Composable
internal fun DecoderMenuItems(
    available: List<String> = decoderOrder,
    active: String?,
    onOff: (() -> Unit)? = null,
    enabled: Boolean = true,
    summaryLabel: String = "Current",
    flatGroups: Boolean = false,
    onSelect: (String) -> Unit,
) {
    var expanded by rememberSaveable { mutableStateOf<String?>(null) }
    DropdownMenuItem(
        text = {
            Text(active?.let { "$summaryLabel: ${decoderLabel(it)}" } ?: "$summaryLabel: None")
        },
        onClick = {},
        enabled = false,
    )
    onOff?.let { off ->
        val state by RadioService.radio.state.collectAsState()
        DropdownMenuItem(
            text = { Text("Off · disable current decoder") },
            enabled = active != null && !state.tuningLocked,
            onClick = { RadioService.radio.userCommands.run(action = off) },
        )
    }
    decoderMenuGroups.forEach { group ->
        val ids = group.ids.filter { it in available }
        if (ids.isNotEmpty()) {
            if (flatGroups) {
                HorizontalDivider()
                ids.forEach { id ->
                    DropdownMenuItem(
                        text = { Text("${decoderLabel(id)}${if (active == id) " ✓" else ""}") },
                        enabled = enabled,
                        onClick = { if (enabled) onSelect(id) },
                    )
                }
                return@forEach
            }

            DropdownMenuItem(
                text = {
                    Text(
                        "${group.label}${if (active in ids) " ✓" else ""} ${if (expanded == group.label) "▾" else "▸"}"
                    )
                },
                onClick = { expanded = if (expanded == group.label) null else group.label },
            )
            if (expanded == group.label)
                ids.forEach { id ->
                    DropdownMenuItem(
                        text = { Text("    ${decoderLabel(id)}${if (active == id) " ✓" else ""}") },
                        enabled = enabled,
                        onClick = { if (enabled) onSelect(id) },
                    )
                }
        }
    }
}
