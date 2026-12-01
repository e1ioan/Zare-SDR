package dev.carpathian.sdr

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.carpathian.sdr.core.signalid.SignalCatalog
import dev.carpathian.sdr.core.signalid.SignalCatalogMatcher
import kotlinx.coroutines.launch

internal data class SignalCatalogAccess(val state: SignalCatalogState, val onImport: () -> Unit)

private fun catalogStatus(catalog: SignalCatalog?) =
    when (val count = catalog?.entries?.size) {
        null -> "No database imported"
        1 -> "1 reference signal"
        else -> "$count reference signals"
    }

/** The same persisted metadata is available in the picker and saved result. No radio commands. */
@Composable
internal fun rememberSignalCatalogAccess(): SignalCatalogAccess {
    val context = LocalContext.current
    val store = remember(context) { SignalCatalogStore.get(context) }
    val state by store.state.collectAsState()
    val scope = rememberCoroutineScope()
    val picker =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null)
                scope.launch {
                    store.import(uri)
                    // Feedback must remain visible after the popup and document picker close.
                    val result = store.state.value
                    val message =
                        if (result.message == "Database imported")
                            "Database imported · " + catalogStatus(result.catalog)
                        else if (result.message != null)
                            "Import failed. See signal database menu for details."
                        else null
                    message?.let {
                        Toast.makeText(context.applicationContext, it, Toast.LENGTH_LONG).show()
                    }
                }
        }
    LaunchedEffect(store) { store.load() }
    return SignalCatalogAccess(state) {
        picker.launch(arrayOf("application/json", "text/*", "application/octet-stream"))
    }
}

/** Anchored in an existing header, never inserts catalog rows into the targeting layout. */
@Composable
internal fun SignalCatalogMenu(access: SignalCatalogAccess, result: Boolean = false) {
    val state = access.state
    val catalog = state.catalog
    val status = catalogStatus(catalog)
    val suffix = if (result) "result" else "picker"
    var expanded by remember { mutableStateOf(false) }
    Box {
        IconButton(
            onClick = { expanded = true },
            modifier =
                Modifier.size(44.dp).testTag("signal-catalog-menu-$suffix").semantics {
                    contentDescription = "Signal database menu"
                    stateDescription = status
                },
        ) {
            Text("⋮", fontSize = 22.sp)
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            DropdownMenuItem(
                text = {
                    Column {
                        Text(if (catalog == null) "Import database" else "Replace database")
                        Text(status, style = MaterialTheme.typography.labelMedium)
                        catalog?.let {
                            Text(
                                "${it.title} · ${it.revision}",
                                style = MaterialTheme.typography.labelSmall,
                            )
                        }
                    }
                },
                onClick = {
                    expanded = false
                    access.onImport()
                },
                enabled = !state.busy,
                modifier = Modifier.testTag("signal-catalog-import-$suffix"),
            )
            if (state.busy || state.message != null) {
                HorizontalDivider()
                Column(
                    Modifier.widthIn(max = 280.dp).padding(horizontal = 12.dp, vertical = 8.dp)
                ) {
                    if (state.busy) {
                        Text("Importing database…", style = MaterialTheme.typography.labelMedium)
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                    }
                    state.message?.let { Text(it, style = MaterialTheme.typography.labelSmall) }
                }
            }
        }
    }
}

/** Only match information belongs in the result body. Import and status live in its menu. */
@Composable
internal fun SignalCatalogCandidates(catalog: SignalCatalog?, card: SignalCard) {
    if (catalog != null && card.proofs.isEmpty()) {
        Column(Modifier.fillMaxWidth()) {
            val matches =
                remember(catalog, card) {
                    SignalCatalogMatcher.match(
                        catalog,
                        card.features,
                        card.plan.target,
                        card.plan.rate,
                        card.plan.selectedWidth,
                    )
                }
            Text(
                "Reference database candidates · not confirmed",
                style = MaterialTheme.typography.titleSmall,
            )
            if (matches.isEmpty()) {
                Text(
                    "No reference matches with sufficient measured evidence.",
                    style = MaterialTheme.typography.bodySmall,
                )
            } else {
                for (match in matches) {
                    HorizontalDivider(Modifier.padding(vertical = 3.dp))
                    Text(match.entry.name, style = MaterialTheme.typography.bodyMedium)
                    Text(
                        "Matches: " + match.evidence.joinToString(", "),
                        style = MaterialTheme.typography.labelSmall,
                    )
                    match.entry.reference?.let {
                        Text(it, style = MaterialTheme.typography.labelSmall)
                    }
                }
                Text(
                    "Reference matches do not confirm a protocol or enable a decoder.",
                    style = MaterialTheme.typography.labelSmall,
                )
            }
        }
    }
}
