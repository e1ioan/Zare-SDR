package dev.carpathian.sdr

import android.content.Context
import androidx.core.content.edit
import dev.carpathian.sdr.core.decoders.voice.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

/** Service-retained presentation snapshot. Native handles stay on VoiceHost's thread. */
class DmrCoordinator(private val canConfigure: () -> Boolean = { true }) {
    val host =
        VoiceHost(
            { source, first, ticket ->
                NativeDmrBackend(
                    source,
                    first,
                    ticket,
                    externalCodec = if (BuildConfig.DMR_VOICE_ENABLED) null else ExternalVoiceCodec,
                )
            },
            AndroidIqRuntime,
            externalCodec = if (BuildConfig.DMR_VOICE_ENABLED) null else ExternalVoiceCodec,
        )
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mutable = MutableStateFlow(host.snapshot())
    val state = mutable.asStateFlow()
    internal var autoRecorder: DmrAutoRecorder? = null
        private set

    private var keyPreferences: android.content.SharedPreferences? = null
    internal var keyStore: DmrKeyAccess? = null
    private val selected = MutableStateFlow<String?>(null)
    internal val selectedKey = selected.asStateFlow()
    @Volatile private var selectedHz = 0L
    private val keyMessage = MutableStateFlow<String?>(null)
    internal val keyError = keyMessage.asStateFlow()

    internal fun applySavedKey(key: DmrSavedKey?, bytes: ByteArray?, hz: Long) {
        if (key == null) host.clearKey()
        else host.loadKey(VoiceKeySpec(key.algorithm, key.keyId, hz), requireNotNull(bytes))
        selected.value = key?.id
        selectedHz = hz
        keyMessage.value = null
        keyPreferences?.edit {
            putString("selected", key?.id)
            putLong("frequency", hz)
        }
    }

    internal fun reportUnavailableChannelKey() {
        keyMessage.value = "Saved channel key is unavailable. Select a key for protected calls."
    }

    internal fun clearSavedSelection(id: String? = null) {
        if (!canConfigure()) return
        if (id == null || selected.value == id) applySavedKey(null, null, 0)
    }

    /** Called before acquisition on its setup worker, never from the IQ callback. */
    internal fun prepareSavedKey(hz: Long) {
        val ref = selected.value ?: return
        if (selectedHz != hz || !host.isEnabled()) return
        val ticket = host.ticket()
        try {
            val (key, bytes) = keyStore?.load(ref) ?: return
            try {
                if (selected.value == ref && selectedHz == hz && host.ticket() == ticket)
                    host.loadKey(VoiceKeySpec(key.algorithm, key.keyId, hz), bytes)
            } finally {
                bytes.fill(0)
            }
        } catch (_: Exception) {
            host.clearKey()
            keyMessage.value = "Key missing or unavailable; select a key"
        }
    }

    internal suspend fun selectSavedKey(ref: String?, hz: Long) {
        check(canConfigure()) { "Radio locked" }
        if (ref == null) {
            clearSavedSelection()
            return
        }
        val ticket = host.ticket()
        var loaded: Pair<DmrSavedKey, ByteArray>? = null
        try {
            withContext(Dispatchers.IO) { loaded = requireNotNull(keyStore).load(ref) }
            check(canConfigure()) { "Radio locked" }
            check(host.ticket() == ticket) { "Radio changed; select the key again" }
            val (key, bytes) = requireNotNull(loaded)
            applySavedKey(key, bytes, hz)
        } finally {
            loaded?.second?.fill(0)
        }
    }

    internal fun setEnabled(enabled: Boolean, channelHz: Long) {
        host.setEnabled(enabled)
        if (enabled) {
            val ticket = host.ticket()
            scope.launch(Dispatchers.IO) { if (host.ticket() == ticket) prepareSavedKey(channelHz) }
        }
    }

    private val reviewStore = DmrUnverifiedStore()
    private val reviewState = MutableStateFlow<List<VoiceUnverifiedFrame>>(emptyList())
    internal val unverifiedFrames = reviewState.asStateFlow()

    internal fun clearUnverified() =
        synchronized(reviewStore) {
            reviewStore.clear()
            reviewState.value = emptyList()
        }

    private val messageStore = DmrMessageStore()
    private val messageState = MutableStateFlow(DmrMessageSnapshot())
    internal val messages = messageState.asStateFlow()

    internal fun clearMessages() {
        messageStore.clear()
    }

    internal fun deleteMessage(sequence: Long) {
        messageStore.delete(sequence)
    }

    private val callTimeline = DmrCallTimeline()
    private val mutableCalls = MutableStateFlow(DmrCallTimelineSnapshot())
    internal val calls = mutableCalls.asStateFlow()
    private val unreadTracker = DmrUnread()
    private val mutableUnread = MutableStateFlow(List(4) { 0 })
    internal val unread = mutableUnread.asStateFlow()
    private val presentationLock = Any()

    private fun receiveCalls(batch: VoiceCallEventBatch) =
        synchronized(presentationLock) {
            mutableCalls.value = callTimeline.accept(batch, System.currentTimeMillis())
            mutableUnread.value = unreadTracker.update(messageState.value, mutableCalls.value)
        }

    internal fun viewPage(page: Int): () -> Unit =
        synchronized(presentationLock) {
            val token = unreadTracker.open(page)
            mutableUnread.value = unreadTracker.counts()
            return@synchronized { synchronized(presentationLock) { unreadTracker.close(token) } }
        }

    internal fun clearCallHistory() =
        synchronized(presentationLock) {
            host.clearHistory()
            mutableCalls.value = callTimeline.clearHistory()
            mutableUnread.value = unreadTracker.update(messageState.value, mutableCalls.value)
        }

    private var preferences: android.content.SharedPreferences? = null

    init {
        scope.launch {
            while (isActive) {
                val epoch = messageStore.epoch()
                val data = host.drainDataEvents()
                for (event in data.events) host.deliverData(event) {
                    messageStore.accept(it, epoch)
                }
                synchronized(presentationLock) {
                    messageState.value = messageStore.snapshot()
                    mutableUnread.value =
                        unreadTracker.update(messageState.value, mutableCalls.value)
                }
                val reviewEpoch = reviewStore.epoch()
                for (event in host.drainUnverifiedFrames()) host.deliverUnverified(event) {
                    reviewStore.accept(it, reviewEpoch)
                }
                synchronized(reviewStore) { reviewState.value = reviewStore.snapshot() }
                if (!host.options().showUnverifiedFrames) clearUnverified()
                mutable.value = host.snapshot()
                delay(80)
            }
        }
    }

    fun restore(context: Context) {
        val p = context.applicationContext.getSharedPreferences("radio", Context.MODE_PRIVATE)
        preferences = p
        if (autoRecorder == null)
            autoRecorder =
                DmrAutoRecorder(
                    context,
                    host,
                    drainEvents = { host.drainCallEvents().also(::receiveCalls) },
                    canConfigure = canConfigure,
                )
        if (keyStore == null) {
            keyStore = distributionDmrKeyStore(context)
            scope.launch(Dispatchers.IO) { runCatching { keyStore?.refresh() } }
            keyPreferences =
                context.applicationContext.getSharedPreferences(
                    "dmr-key-selection",
                    Context.MODE_PRIVATE,
                )
            selected.value = keyPreferences?.getString("selected", null)
            selectedHz = keyPreferences?.getLong("frequency", 0) ?: 0
        }
        host.setOptions(
            VoiceOptions(
                p.getInt("dmrSlotV1", 0).coerceIn(0, 2),
                p.getInt("dmrColorV1", -1).coerceIn(-1, 15),
                p.getLong("dmrTargetV1", 0).coerceIn(0, 16777215),
                showUnverifiedFrames = p.getBoolean("dmrShowUnverifiedFramesV1", false),
            )
        )
    }

    fun choose(options: VoiceOptions) {
        if (!canConfigure()) return
        restoreOptions(options)
    }

    internal fun restoreOptions(options: VoiceOptions) {
        host.setOptions(options)
        if (!options.showUnverifiedFrames) clearUnverified()
        preferences?.edit {
            putInt("dmrSlotV1", options.slot)
            putInt("dmrColorV1", options.color)
            putLong("dmrTargetV1", options.target)
            putBoolean("dmrShowUnverifiedFramesV1", options.showUnverifiedFrames)
        }
        mutable.value = host.snapshot()
    }
}
