package dev.carpathian.sdr

import android.content.Context
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import dev.carpathian.sdr.core.decoders.voice.VoiceKeySpec
import dev.carpathian.sdr.core.decoders.voice.VoiceSnapshot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

internal fun distributionDmrKeyStore(context: Context): DmrKeyAccess? = DmrKeyStore.get(context)

@Composable
internal fun ChannelDmrKeyControl(
    fullscreen: Boolean,
    keyRef: String?,
    m17: Boolean = false,
    onSelect: (String?) -> Unit,
) {
    var showKeys by remember { mutableStateOf(false) }
    val keyStore = rememberDmrKeyStore()
    val keys by keyStore.entries.collectAsState()
    LaunchedEffect(keyStore) {
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            runCatching { keyStore.refresh() }
        }
    }
    if (showKeys) DmrKeysPanel(fullscreen, keyRef, { showKeys = false }, m17, keyStore, onSelect)

    OutlinedButton(onClick = { showKeys = true }, modifier = Modifier.fillMaxWidth()) {
        Text(
            "Key · " +
                (if (keyRef == null) "None"
                else keys.firstOrNull { it.id == keyRef }?.name ?: "Key missing")
        )
    }
}

@Composable
internal fun DmrSessionKeyControl(
    coordinator: DmrCoordinator,
    state: VoiceSnapshot,
    audioState: RadioState?,
    fullscreen: Boolean,
    unlocked: Boolean,
    onError: (String) -> Unit,
) {
    var keyEditor by remember { mutableStateOf(false) }
    TextButton(onClick = { keyEditor = true }, enabled = unlocked) {
        Text(
            state.aesKeyId?.let {
                if (state.keyStatus.spec?.algorithm == VoiceKeySpec.MOTOROLA_BP)
                    "Motorola Basic Privacy key loaded · select / manage"
                else
                    "${VoiceKeySpec.label(state.keyStatus.spec?.algorithm)} key $it loaded · select / manage"
            } ?: "Select DMR key…"
        )
    }
    coordinator.keyError.collectAsState().value?.let {
        Text(it, color = MaterialTheme.colorScheme.error)
    }
    val savedRef by coordinator.selectedKey.collectAsState()
    val savedKeys by rememberDmrKeyStore().entries.collectAsState()
    savedRef?.let { ref ->
        Text(
            "Key · " + (savedKeys.firstOrNull { it.id == ref }?.name ?: "Key missing"),
            style = MaterialTheme.typography.bodySmall,
        )
    }
    state.aesKeyId?.let {
        Text(
            "Session key $it · ${state.aesChannelHz} Hz. Requires a supported call header.",
            style = MaterialTheme.typography.bodySmall,
        )
    }
    val keyScope = rememberCoroutineScope()
    if (keyEditor) {
        DmrKeysPanel(
            fullscreen,
            coordinator.selectedKey.collectAsState().value,
            { keyEditor = false },
        ) { ref ->
            val hz =
                state.source?.channelHz
                    ?: audioState?.let { it.config.frequencyHz + it.channelOffsetHz }
            if (hz != null)
                keyScope.launch {
                    try {
                        coordinator.selectSavedKey(ref, hz)
                    } catch (_: Exception) {
                        coordinator.clearSavedSelection()
                        onError("Key unavailable or radio changed; select again")
                    }
                }
        }
    }
}

@Composable
internal fun M17SessionKeyControl(
    fullscreen: Boolean,
    radio: RadioState,
    view: M17View,
    keyScope: CoroutineScope,
) {
    val store = rememberDmrKeyStore()
    val entries by store.entries.collectAsState()
    var picker by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(store) {
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            runCatching { store.refresh() }
        }
    }
    val hz = radio.config.frequencyHz + radio.channelOffsetHz
    TextButton(onClick = { picker = true }, enabled = radioControlsUnlocked()) {
        Text("Select M17 key…")
    }
    view.keyRef?.let { ref ->
        val name =
            if (view.keyMissing) "Key missing"
            else entries.firstOrNull { it.id == ref }?.name ?: "Selected M17 key"
        Text("Key · $name", style = MaterialTheme.typography.bodySmall)
    }
    message?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    if (picker)
        DmrKeysPanel(fullscreen, view.keyRef, { picker = false }, m17 = true, store = store) { ref
            ->
            val revision = M17Runtime.vaultRevision
            val expected = M17Runtime.selectionRevision
            fun current(): Boolean {
                val receiver = RadioService.radio.state.value
                return RadioService.radio.userCommands.allows() &&
                    radio.sourceId == receiver.sourceId &&
                    hz == receiver.config.frequencyHz + receiver.channelOffsetHz
            }
            if (!current() || !M17Runtime.selectIfCurrent(expected, ref, null, null, hz, revision))
                return@DmrKeysPanel
            message = null
            if (ref == null) return@DmrKeysPanel
            val ticket = expected + 1
            keyScope.launch {
                var loaded: Pair<DmrSavedKey, ByteArray>? = null
                try {
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        loaded = store.load(ref)
                    }
                    val profile =
                        loaded
                            ?.first
                            ?.algorithm
                            ?.let(dev.carpathian.sdr.core.decoders.M17KeyProfile::fromVault)
                    if (current())
                        M17Runtime.selectIfCurrent(
                            ticket,
                            ref,
                            profile,
                            loaded?.second,
                            hz,
                            revision,
                        )
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (_: Exception) {
                    if (current() && ticket == M17Runtime.selectionRevision)
                        message = "Key unavailable. Select again."
                } finally {
                    loaded?.second?.fill(0)
                }
            }
        }
}
