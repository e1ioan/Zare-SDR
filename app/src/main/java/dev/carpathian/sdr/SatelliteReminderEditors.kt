package dev.carpathian.sdr

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import dev.carpathian.sdr.core.satellite.*

internal fun leadLabel(minutes: Int) =
    when (minutes) {
        30 -> "30 min"
        60 -> "1 h"
        120 -> "2 h"
        1440 -> "1 day"
        else -> "$minutes min"
    }

@Composable
internal fun PassBell(count: Int, enabled: Boolean, onClick: () -> Unit) {
    IconButton(onClick = onClick, enabled = enabled) {
        BadgedBox(badge = { if (count > 0) Badge { Text(count.toString()) } }) {
            Icon(
                painterResource(R.drawable.ic_satellite_bell),
                if (count > 0) "Edit $count pass reminders" else "Set pass reminders",
            )
        }
    }
}

@Composable
internal fun ReminderEditor(
    name: String,
    initial: List<Int>,
    pass: Boolean,
    dismiss: () -> Unit,
    inherit: () -> Unit,
    save: (List<Int>) -> Unit,
) {
    var selected by remember { mutableStateOf(initial.toSet()) }
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(if (pass) "Reminders for this pass" else "Default pass reminders") },
        text = {
            Column {
                Text(name)
                Text("Choose any combination before AOS. None turns alerts off.")
                ReminderPolicy.LEADS.forEach { lead ->
                    Row {
                        Checkbox(
                            lead in selected,
                            { checked ->
                                selected = if (checked) selected + lead else selected - lead
                            },
                        )
                        Text(leadLabel(lead))
                    }
                }
                if (pass) TextButton(onClick = inherit) { Text("Use satellite defaults") }
            }
        },
        confirmButton = {
            LiveImageLayerAnchor()
            TextButton(onClick = { save(selected.sorted()) }) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = dismiss) { Text("Cancel") } },
    )
}

@Composable
internal fun SatelliteMinimumDialog(
    entry: SatelliteEntry,
    dismiss: () -> Unit,
    save: (Double?) -> Unit,
) {
    var value by remember { mutableStateOf(entry.minimumElevation?.toString().orEmpty()) }
    var issue by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text("Satellite minimum elevation") },
        text = {
            Column {
                Text("${entry.name} · blank uses the global filter")
                OutlinedTextField(
                    value,
                    { value = it },
                    singleLine = true,
                    label = { Text("0–89° or blank") },
                )
                Text(issue)
            }
        },
        confirmButton = {
            LiveImageLayerAnchor()
            TextButton(
                onClick = {
                    runCatching {
                            val n = value.takeIf { it.isNotBlank() }?.toDouble()
                            require(n == null || n.isFinite() && n in 0.0..89.0)
                            save(n)
                        }
                        .onFailure { issue = "Enter 0–89° or leave blank" }
                }
            ) {
                Text("Save")
            }
        },
        dismissButton = { TextButton(onClick = dismiss) { Text("Cancel") } },
    )
}
