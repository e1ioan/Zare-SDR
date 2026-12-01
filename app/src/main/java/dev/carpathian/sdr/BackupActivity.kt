package dev.carpathian.sdr

import android.app.Activity
import android.content.Context
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import dev.carpathian.sdr.library.DocumentRecordingFolder
import dev.carpathian.sdr.library.LibraryRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class BackupModel : ViewModel() {
    var busy by mutableStateOf(false)
    var status by mutableStateOf("")
    var document by mutableStateOf<String?>(null)
    var summary by mutableStateOf("")
    var restored by mutableStateOf(false)
    var pendingRestore by mutableStateOf(false)
    var confirmBackup by mutableStateOf(false)
    var completion by mutableStateOf<String?>(null)
    val progress = MutableStateFlow("")
    var initialized = false
    var selection by mutableStateOf(RestoreSelection())

    fun resumeRestore(app: Context) = perform {
        val recovered =
            withContext(Dispatchers.IO) {
                requireBackupIdle()
                val store = BackupStore(app)
                pendingRestore = store.hasPending()
                try {
                    store.recover()
                } finally {
                    pendingRestore = store.hasPending()
                }
            }
        if (recovered) {
            restored = true
            completion = "Restore complete"
        }
    }

    fun perform(action: suspend () -> Unit) {
        if (busy) return
        busy = true
        status = ""
        progress.value = ""
        viewModelScope.launch {
            try {
                action()
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                status = e.message?.take(240) ?: "Backup operation failed"
            } finally {
                busy = false
            }
        }
    }
}

internal fun requireBackupIdle() {
    val s = RadioService.radio.state.value
    check(!s.running && !s.audioFinalizing && !RadioService.player.state.value.active) {
        "Stop reception and playback first"
    }
}

class BackupActivity : ComponentActivity() {
    private val model by lazy { ViewModelProvider(this)[BackupModel::class.java] }
    private val save =
        registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri
            ->
            if (uri != null)
                model.perform {
                    val app = applicationContext
                    withContext(Dispatchers.IO) {
                        requireBackupIdle()
                        val text = BackupStore(app).export()
                        val stream =
                            app.contentResolver.openOutputStream(uri, "wt")
                                ?: error("Cannot open destination")
                        stream.use {
                            it.write(text.toByteArray(Charsets.UTF_8))
                            it.flush()
                        }
                    }
                    model.completion = "Backup complete"
                }
        }
    private val load =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null)
                model.perform {
                    model.document = null
                    val app = applicationContext
                    val text =
                        withContext(Dispatchers.IO) {
                            requireBackupIdle()
                            app.contentResolver.openInputStream(uri)?.use {
                                val value = BackupFormat.read(it)
                                BackupFormat.encode(value) to value.summary
                            } ?: error("Cannot open backup")
                        }
                    model.selection = RestoreSelection()
                    model.summary = text.second
                    model.document = text.first
                    model.status = ""
                }
        }

    private val exportDirectory =
        registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            if (uri != null) transferRecordings(uri, true)
        }
    private val importDirectory =
        registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            if (uri != null) transferRecordings(uri, false)
        }

    private fun transferRecordings(uri: Uri, export: Boolean) {
        val app = applicationContext
        model.perform {
            model.status =
                withContext(Dispatchers.IO) {
                    requireBackupIdle()
                    val repo = LibraryRepository.get(app)
                    val dir = DocumentRecordingFolder(app.contentResolver, uri)
                    val progress: (Int, Int) -> Unit = { i, n ->
                        model.progress.value = "Recording ${i+1} of $n"
                    }
                    if (export) {
                        val (name, out) =
                            dir.newExport(
                                "Zare-recordings-${java.time.LocalDate.now()}-${java.util.UUID.randomUUID().toString().take(8)}"
                            )
                        try {
                            val count = repo.exportAll(out, progress)
                            "Exported $count recordings. To import them, select the $name folder."
                        } catch (e: Exception) {
                            runCatching { out.discardNewExport() }
                            throw e
                        }
                    } else {
                        RadioService.radio.userCommands.requireUnlocked()
                        val result = repo.importAll(dir, progress)
                        "Imported ${result.added} recordings. Already present: ${result.existing}."
                    }
                }
            model.completion =
                if (export) "Recording export complete" else "Recording import complete"
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!model.initialized) {
            model.initialized = true
            model.resumeRestore(applicationContext)
        }
        setContent {
            BackHandler(enabled = model.busy || model.pendingRestore || model.restored) {}
            MaterialTheme(colorScheme = darkColorScheme()) {
                Surface(Modifier.fillMaxSize()) {
                    Column(
                        Modifier.fillMaxSize()
                            .safeDrawingPadding()
                            .verticalScroll(rememberScrollState())
                            .padding(20.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Text("Backup / restore", style = MaterialTheme.typography.headlineSmall)
                        Text(
                            "Channels, zones, bands, receiver and decoder settings, the Signal ID database, satellites and reminders. Recordings and decoded images are separate. Back up your decryption keys separately using Export keys in the key manager."
                        )
                        Button(
                            onClick = { model.confirmBackup = true },
                            enabled = !model.busy && !model.pendingRestore,
                        ) {
                            Text("Save backup")
                        }
                        OutlinedButton(
                            onClick = {
                                load.launch(
                                    arrayOf(
                                        "application/json",
                                        "application/octet-stream",
                                        "text/plain",
                                    )
                                )
                            },
                            enabled = !model.busy && !model.pendingRestore,
                        ) {
                            Text("Choose backup to restore")
                        }
                        HorizontalDivider()
                        Text("Recordings", style = MaterialTheme.typography.titleMedium)
                        Text(
                            "Transfer WAV and IQ recordings, including Trash, with their titles and notes. Restore settings first on the new phone to reconnect saved channels. Export decoded images separately from Library → Images."
                        )
                        OutlinedButton(
                            onClick = { exportDirectory.launch(null) },
                            enabled = !model.busy && !model.pendingRestore,
                        ) {
                            Text("Export all recordings")
                        }
                        OutlinedButton(
                            onClick = { importDirectory.launch(null) },
                            enabled = !model.busy && !model.pendingRestore,
                        ) {
                            Text("Import recordings from folder")
                        }
                        val progress by model.progress.collectAsState()
                        if (model.busy && progress.isNotBlank()) Text(progress)
                        if (model.busy) CircularProgressIndicator()
                        if (model.status.isNotEmpty()) Text(model.status)
                        if (model.pendingRestore && model.document == null) {
                            OutlinedButton(
                                onClick = { model.resumeRestore(applicationContext) },
                                enabled = !model.busy,
                            ) {
                                Text("Retry restore")
                            }
                        }
                        TextButton(
                            onClick = { finish() },
                            enabled = !model.busy && !model.pendingRestore,
                        ) {
                            Text("Back")
                        }
                    }
                    model.document?.let { document ->
                        AlertDialog(
                            onDismissRequest = {
                                if (!model.busy && !model.pendingRestore) model.document = null
                            },
                            title = { Text("Restore from backup") },
                            text = {
                                Column(Modifier.verticalScroll(rememberScrollState())) {
                                    Text("Backup: ${model.summary}")
                                    RestorePart.entries.forEach { part ->
                                        Row(
                                            Modifier.fillMaxWidth()
                                                .heightIn(min = 48.dp)
                                                .toggleable(
                                                    value = part in model.selection.parts,
                                                    enabled = !model.busy && !model.pendingRestore,
                                                    role = Role.Checkbox,
                                                    onValueChange = { checked ->
                                                        model.selection =
                                                            RestoreSelection(
                                                                if (checked)
                                                                    model.selection.parts + part
                                                                else model.selection.parts - part
                                                            )
                                                    },
                                                ),
                                            verticalAlignment = Alignment.CenterVertically,
                                        ) {
                                            Checkbox(
                                                checked = part in model.selection.parts,
                                                onCheckedChange = null,
                                                enabled = !model.busy && !model.pendingRestore,
                                            )
                                            Text(part.label)
                                        }
                                    }
                                    Text(
                                        "Replaces selected data. Files stay; links to removed channels are cleared."
                                    )
                                    if (
                                        RestorePart.CHANNELS !in model.selection.parts &&
                                            (RestorePart.ZONES in model.selection.parts ||
                                                RestorePart.FAVORITES in model.selection.parts)
                                    )
                                        Text(
                                            "Zones and favorites skip channels missing from this library."
                                        )
                                    if (model.status.isNotEmpty()) Text(model.status)
                                }
                            },
                            confirmButton = {
                                LiveImageLayerAnchor()
                                TextButton(
                                    enabled = !model.busy && model.selection.parts.isNotEmpty(),
                                    onClick = {
                                        val app = applicationContext
                                        val selection = model.selection
                                        model.perform {
                                            withContext(Dispatchers.IO) {
                                                requireBackupIdle()
                                                val store = BackupStore(app)
                                                model.pendingRestore = true
                                                try {
                                                    if (!store.recover()) {
                                                        RadioService.radio.userCommands
                                                            .requireUnlocked()
                                                        store.restore(document, selection)
                                                    }
                                                } finally {
                                                    model.pendingRestore = store.hasPending()
                                                }
                                            }
                                            model.document = null
                                            model.restored = true
                                            model.completion = "Restore complete"
                                        }
                                    },
                                ) {
                                    Text("Restore")
                                }
                            },
                            dismissButton = {
                                TextButton(
                                    enabled = !model.busy && !model.pendingRestore,
                                    onClick = { model.document = null },
                                ) {
                                    Text("Cancel")
                                }
                            },
                        )
                    }
                    if (model.confirmBackup)
                        AlertDialog(
                            onDismissRequest = { model.confirmBackup = false },
                            title = { Text("Save settings backup") },
                            text = {
                                Text(
                                    "Recordings are not included. Choose Export all recordings to copy them and their metadata to a folder. Decryption keys are not backed up. Use Export keys in the key manager and keep the password separately."
                                )
                            },
                            confirmButton = {
                                TextButton(
                                    onClick = {
                                        model.confirmBackup = false
                                        save.launch("Zare-backup-${java.time.LocalDate.now()}.json")
                                    }
                                ) {
                                    Text("Save settings backup")
                                }
                            },
                            dismissButton = {
                                TextButton(
                                    onClick = {
                                        model.confirmBackup = false
                                        exportDirectory.launch(null)
                                    }
                                ) {
                                    Text("Export all recordings")
                                }
                            },
                        )
                    model.completion?.let { title ->
                        val close = {
                            model.completion = null
                            if (model.restored) {
                                setResult(Activity.RESULT_OK)
                                finish()
                            }
                        }
                        AlertDialog(
                            onDismissRequest = close,
                            title = { Text(title) },
                            text = {
                                Text(
                                    when (title) {
                                        "Backup complete" ->
                                            "Settings saved. You can now export your recordings. Remember to export decryption keys separately."
                                        "Restore complete" ->
                                            "The selected settings were restored. Recordings and keys can be imported separately."
                                        else -> model.status
                                    }
                                )
                            },
                            confirmButton = { TextButton(onClick = close) { Text("Done") } },
                            dismissButton = {
                                if (title == "Backup complete")
                                    TextButton(
                                        onClick = {
                                            model.completion = null
                                            exportDirectory.launch(null)
                                        }
                                    ) {
                                        Text("Export all recordings")
                                    }
                            },
                        )
                    }
                }
            }
        }
    }
}
