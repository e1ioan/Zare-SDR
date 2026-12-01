package dev.carpathian.sdr

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import dev.carpathian.sdr.core.decoders.M17KeyProfile
import dev.carpathian.sdr.core.decoders.voice.VoiceKeySpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun DmrKeysPanel(
    fullscreen: Boolean,
    selected: String?,
    onDismiss: () -> Unit,
    m17: Boolean = false,
    store: DmrKeyStore = rememberDmrKeyStore(),
    onSelect: (String?) -> Unit,
) {
    if (!radioControlsUnlocked()) {
        ReceiverPanel(if (m17) "M17 keys" else "DMR keys", fullscreen, onDismiss) {
            Text("Radio controls locked. Hold the lock control to unlock before changing keys.")
        }
        return
    }
    val context = LocalContext.current
    val entries by store.entries.collectAsState()
    val scope = rememberCoroutineScope()
    var editing by remember { mutableStateOf<DmrSavedKey?>(null) }
    var creating by remember { mutableStateOf(false) }
    var removing by remember { mutableStateOf<DmrSavedKey?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var transfer by remember { mutableStateOf<String?>(null) }
    var password by remember { mutableStateOf("") }
    var pendingPassword by remember { mutableStateOf<CharArray?>(null) }
    var transferring by remember { mutableStateOf(false) }
    DisposableEffect(Unit) { onDispose { pendingPassword?.fill('\u0000') } }
    val exporter =
        rememberLauncherForActivityResult(
            ActivityResultContracts.CreateDocument("application/octet-stream")
        ) { uri ->
            val pass = pendingPassword
            pendingPassword = null
            if (uri == null || pass == null) {
                pass?.fill('\u0000')
                transferring = false
            } else
                scope.launch {
                    try {
                        withContext(Dispatchers.IO) {
                            val data = store.export(pass)
                            try {
                                requireNotNull(context.contentResolver.openOutputStream(uri, "wt"))
                                    .use { it.write(data) }
                            } finally {
                                data.fill(0)
                            }
                        }
                        error = "Keys exported"
                    } catch (_: Exception) {
                        error = "Cannot export keys"
                    } finally {
                        pass.fill('\u0000')
                        transferring = false
                    }
                }
        }
    val importer =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            val pass = pendingPassword
            pendingPassword = null
            if (uri == null || pass == null) {
                pass?.fill('\u0000')
                transferring = false
            } else
                scope.launch {
                    try {
                        val count =
                            withContext(Dispatchers.IO) {
                                val data =
                                    requireNotNull(context.contentResolver.openInputStream(uri))
                                        .use { input ->
                                            val buffer = ByteArray(65601)
                                            var size = 0
                                            while (size < buffer.size) {
                                                val n = input.read(buffer, size, buffer.size - size)
                                                if (n < 0) break
                                                if (n == 0) continue
                                                size += n
                                            }
                                            buffer.copyOf(size)
                                        }
                                try {
                                    store.import(data, pass)
                                } finally {
                                    data.fill(0)
                                }
                            }
                        error = "Imported $count keys"
                    } catch (_: Exception) {
                        error = "Cannot import: password, file or conflicting key"
                    } finally {
                        pass.fill('\u0000')
                        transferring = false
                    }
                }
        }
    LaunchedEffect(store) {
        try {
            withContext(Dispatchers.IO) { store.refresh() }
        } catch (_: Exception) {
            error = "Cannot open key storage"
        }
    }
    ReceiverPanel(
        if (m17) "M17 keys" else "DMR keys",
        fullscreen,
        { if (!transferring) onDismiss() },
    ) {
        TextButton(
            enabled = !transferring,
            onClick = {
                onSelect(null)
                onDismiss()
            },
        ) {
            Text("None")
        }
        entries
            .filter { (M17KeyProfile.fromVault(it.algorithm) != null) == m17 }
            .forEach { k ->
                var menu by remember(k.id) { mutableStateOf(false) }
                Row {
                    TextButton(
                        enabled = !transferring,
                        onClick = {
                            onSelect(k.id)
                            onDismiss()
                        },
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(
                            "${if(selected==k.id) "✓ " else ""}${k.name} · ${VaultKeyProfile.label(k.algorithm)}" +
                                if (!VaultKeyProfile.hasKeyId(k.algorithm)) ""
                                else " · ID ${k.keyId}"
                        )
                    }
                    Box {
                        TextButton(onClick = { menu = true }) { Text("⋮") }
                        DropdownMenu(menu, { menu = false }) {
                            DropdownMenuItem(
                                text = { Text("Edit") },
                                onClick = {
                                    menu = false
                                    editing = k
                                },
                            )
                            DropdownMenuItem(
                                text = { Text("Delete") },
                                onClick = {
                                    menu = false
                                    removing = k
                                },
                            )
                        }
                    }
                }
            }
        TextButton(onClick = { creating = true }) { Text("Add key") }
        Row {
            TextButton(enabled = !transferring, onClick = { transfer = "Export" }) {
                Text("Export keys")
            }
            TextButton(enabled = !transferring, onClick = { transfer = "Import" }) {
                Text("Import keys")
            }
        }
        Text(
            "Keys stay on this phone and are excluded from ordinary backups.",
            style = MaterialTheme.typography.bodySmall,
        )
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    }
    transfer?.let { action ->
        AlertDialog(
            onDismissRequest = {
                transfer = null
                password = ""
            },
            title = { Text("$action DMR and M17 keys") },
            text = {
                OutlinedTextField(
                    password,
                    { password = it.take(256) },
                    label = { Text("Password · at least 8 characters") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                )
            },
            confirmButton = {
                LiveImageLayerAnchor()
                TextButton(
                    enabled = password.length >= 8,
                    onClick = {
                        pendingPassword = password.toCharArray()
                        password = ""
                        transfer = null
                        transferring = true
                        if (action == "Export") exporter.launch("Zare-keys.zarekeys")
                        else importer.launch(arrayOf("*/*"))
                    },
                ) {
                    Text(action)
                }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        transfer = null
                        password = ""
                    }
                ) {
                    Text("Cancel")
                }
            },
        )
    }
    if (creating || editing != null) {
        var name by remember(editing) { mutableStateOf(editing?.name ?: "") }
        var keyId by remember(editing) { mutableStateOf(editing?.keyId?.toString() ?: "1") }
        var algorithm by
            remember(editing) {
                mutableStateOf(
                    editing?.algorithm
                        ?: if (m17) M17KeyProfile.AES_256.vaultId else VoiceKeySpec.AES_256
                )
            }
        var algorithmMenu by remember { mutableStateOf(false) }
        val basic = algorithm == VoiceKeySpec.MOTOROLA_BP
        val digits = VaultKeyProfile.bytes(algorithm) * 2
        val mayKeep = editing != null && editing?.algorithm == algorithm
        var hex by remember { mutableStateOf("") }
        var busy by remember { mutableStateOf(false) }
        var failure by remember { mutableStateOf<String?>(null) }
        ReceiverPanel(
            if (creating) "Add key" else "Edit key",
            fullscreen,
            {
                if (!busy) {
                    creating = false
                    editing = null
                    hex = ""
                }
            },
        ) {
            OutlinedTextField(
                name,
                { if (it.length <= 80) name = it },
                modifier = Modifier.fillMaxWidth(),
                label = { Text("Name") },
                singleLine = true,
            )
            if (VaultKeyProfile.hasKeyId(algorithm))
                OutlinedTextField(
                    keyId,
                    { if (it.length <= 3 && it.all(Char::isDigit)) keyId = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("Key ID · 0–255") },
                    singleLine = true,
                )
            Box {
                TextButton(enabled = !busy, onClick = { algorithmMenu = true }) {
                    Text("Algorithm: ${VaultKeyProfile.label(algorithm)}")
                }
                DropdownMenu(algorithmMenu, { algorithmMenu = false }) {
                    (if (m17) M17KeyProfile.entries.map { it.vaultId }
                        else
                            listOf(
                                VoiceKeySpec.MOTOROLA_BP,
                                VoiceKeySpec.ARC4,
                                VoiceKeySpec.AES_128,
                                VoiceKeySpec.AES_256,
                            ))
                        .forEach { value ->
                            DropdownMenuItem(
                                text = { Text(VaultKeyProfile.label(value)) },
                                onClick = {
                                    algorithmMenu = false
                                    if (algorithm != value) {
                                        algorithm = value
                                        hex = ""
                                        failure = null
                                    }
                                },
                            )
                        }
                }
            }
            OutlinedTextField(
                hex,
                {
                    val v = it.filterNot(Char::isWhitespace)
                    if (basic) {
                        if (v.length <= 6) hex = v
                    } else if (v.length <= digits && v.all { c -> c.digitToIntOrNull(16) != null })
                        hex = v
                },
                modifier = Modifier.fillMaxWidth(),
                label = { Text(if (mayKeep) "New key" else "Key") },
                singleLine = true,
                supportingText = {
                    Column {
                        Text(
                            if (basic)
                                parseMotorolaBasicKey(hex)?.interpretation()
                                    ?: "Enter 1–255 or four hex digits (for example 0x1F00)."
                            else
                                "1–$digits hex digits. Short keys are padded with leading zeros on save."
                        )
                        if (mayKeep) Text("Leave blank to keep the saved key.")
                    }
                },
                visualTransformation = PasswordVisualTransformation(),
            )
            failure?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            Button(
                enabled = !busy,
                onClick = {
                    val id = if (!VaultKeyProfile.hasKeyId(algorithm)) 0 else keyId.toIntOrNull()
                    if (
                        name.isBlank() || id == null || id !in 0..255 || (hex.isEmpty() && !mayKeep)
                    )
                        failure =
                            if (m17) "Enter a name and key"
                            else if (basic) "Enter a name and BP key"
                            else if (mayKeep) "Enter a name and key ID"
                            else "Enter a name, key ID and 1–$digits hex digits"
                    else {
                        val bytes =
                            try {
                                if (hex.isEmpty()) null else decodeDmrEditorKey(hex, algorithm)
                            } catch (_: IllegalArgumentException) {
                                failure =
                                    if (m17) "Enter valid hex. A scrambler seed must be nonzero."
                                    else "Enter a key number 1–255 or four hex digits"
                                return@Button
                            }
                        busy = true
                        scope.launch {
                            try {
                                withContext(Dispatchers.IO) {
                                    store.save(editing?.id, name, id, bytes, algorithm).also {
                                        RadioService.radio.dmr.clearSavedSelection(it.id)
                                    }
                                }
                                hex = ""
                                creating = false
                                editing = null
                            } catch (_: Exception) {
                                failure = "Cannot save key"
                            } finally {
                                bytes?.fill(0)
                                busy = false
                            }
                        }
                    }
                },
            ) {
                Text("Save")
            }
        }
    }
    removing?.let { k ->
        AlertDialog(
            onDismissRequest = { removing = null },
            title = { Text("Delete ${k.name}?") },
            text = { Text("Linked channels will show Key missing.") },
            confirmButton = {
                LiveImageLayerAnchor()
                TextButton(
                    onClick = {
                        removing = null
                        scope.launch {
                            try {
                                withContext(Dispatchers.IO) {
                                    store.delete(k.id)
                                    RadioService.radio.dmr.clearSavedSelection(k.id)
                                }
                            } catch (_: Exception) {
                                error = "Cannot delete key"
                            }
                        }
                    }
                ) {
                    Text("Delete")
                }
            },
            dismissButton = { TextButton(onClick = { removing = null }) { Text("Cancel") } },
        )
    }
}

@Composable
internal fun rememberDmrKeyStore(): DmrKeyStore {
    val context = LocalContext.current
    return remember(context.applicationContext) { DmrKeyStore.get(context) }
}
