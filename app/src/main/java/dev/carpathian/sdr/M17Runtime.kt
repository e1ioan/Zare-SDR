package dev.carpathian.sdr

import android.content.SharedPreferences
import dev.carpathian.sdr.core.decoders.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal data class M17Observation(
    val source: IqClock,
    val hz: Long,
    val sample: Long,
    val fraction: Int,
    val observedMillis: Long?,
    val link: M17Link,
)

internal data class M17Call(val start: M17Observation, val latest: M17Observation)

internal data class M17Message(val at: M17Observation, val data: M17Event.Data)

internal data class M17View(
    val enabled: Boolean = false,
    val status: String = "Off",
    val current: M17Call? = null,
    val calls: List<M17Call> = emptyList(),
    val messages: List<M17Message> = emptyList(),
    val limit: Int = PACKET_HISTORY_LIMIT,
    val rejected: Long = 0,
    val audioDrops: Long = 0,
    val keyRef: String? = null,
    val keyMissing: Boolean = false,
)

internal const val M17_HISTORY_LIMIT_KEY = "decoderHistoryLength"

internal object M17Runtime {
    private val mutable = MutableStateFlow(M17View())
    val state = mutable.asStateFlow()
    @Volatile
    var ticket = 0L
        private set

    @Volatile var wake: (() -> Unit)? = null
    private var preferences: SharedPreferences? = null
    private var audioEpoch = -1L

    private data class Speech(val pcm: ShortArray, val current: () -> Boolean)

    private val audio = ArrayDeque<Speech>()
    private var playing: (() -> Boolean)? = null
    private var binding: Any? = null

    private val key = M17SessionKey()
    private var sourceScope: String? = null
    @Volatile
    var selectionRevision = 0L
        private set

    @Volatile
    var vaultRevision = 0L
        private set

    @Synchronized
    fun selectKey(
        ref: String?,
        profile: M17KeyProfile?,
        bytes: ByteArray?,
        hz: Long,
        revision: Long,
    ) {
        closeCall()
        flush()
        binding = null
        selectionRevision++
        ticket++
        key.install(ref, profile, if (revision == vaultRevision) bytes else null, hz, sourceScope)
        mutable.value =
            mutable.value.copy(keyRef = ref, keyMissing = ref != null && key.profile == null)
        wake?.invoke()
    }

    @Synchronized
    fun selectIfCurrent(
        expected: Long,
        ref: String?,
        profile: M17KeyProfile?,
        bytes: ByteArray?,
        hz: Long,
        revision: Long,
    ): Boolean {
        if (selectionRevision != expected) return false
        selectKey(ref, profile, bytes, hz, revision)
        return true
    }

    @Synchronized
    fun vaultChanged(id: String) {
        vaultRevision++
        if (key.reference == id) selectKey(null, null, null, 0, vaultRevision)
    }

    @Synchronized fun selectedProfile(owner: Any) = if (binding === owner) key.profile else null

    @Synchronized
    fun openPayload(
        owner: Any,
        selected: Long,
        profile: M17KeyProfile,
        lsf: ByteArray,
        fn: Int,
        payload: ByteArray,
    ) = binding === owner && selected == ticket && key.open(profile, lsf, fn, payload)

    @Synchronized
    fun recordProtected(
        owner: Any,
        selected: Long,
        sample: Long,
        current: () -> Boolean,
        record: (Long) -> Unit,
    ) {
        if (binding === owner && selected == ticket && current()) record(sample)
    }

    @Synchronized
    fun restore(prefs: SharedPreferences) {
        preferences = prefs
        limit(prefs.getInt(M17_HISTORY_LIMIT_KEY, PACKET_HISTORY_LIMIT), false)
    }

    @Synchronized
    fun limit(value: Int, persist: Boolean = true) {
        val n = value.coerceIn(1, 256)
        mutable.value =
            mutable.value.let {
                it.copy(limit = n, calls = it.calls.takeLast(n), messages = it.messages.takeLast(n))
            }
        if (persist) preferences?.edit()?.putInt(M17_HISTORY_LIMIT_KEY, n)?.apply()
    }

    @Synchronized
    fun setEnabled(enabled: Boolean) {
        if (!enabled) {
            selectionRevision++
            key.clear()
            sourceScope = null
            mutable.value = mutable.value.copy(keyRef = null, keyMissing = false)
        }
        if (state.value.enabled == enabled) return
        ticket++
        closeCall()
        flush()
        binding = null
        mutable.value =
            mutable.value.copy(
                enabled = enabled,
                status = if (enabled) "Waiting for M17" else "Off",
            )
        wake?.invoke()
    }

    private fun closeCall() {
        val v = mutable.value
        val call = v.current ?: return
        mutable.value =
            v.copy(
                current = null,
                calls = (v.calls + call).takeLast(v.limit),
                status = "Waiting for M17",
            )
    }

    private fun flush() {
        audio.forEach { it.pcm.fill(0) }
        audio.clear()
        playing = null
        audioEpoch--
    }

    @Synchronized
    fun bind(owner: Any, selected: Long, source: String, hz: Long) {
        if (ticket != selected || !state.value.enabled) return
        closeCall()
        flush()
        key.bind(source, hz)
        sourceScope = source
        mutable.value =
            mutable.value.copy(
                keyRef = key.reference,
                keyMissing = key.reference != null && key.profile == null,
            )
        binding = owner
    }

    @Synchronized
    fun retire(owner: Any, cancel: Boolean) {
        if (binding !== owner) return
        closeCall()
        if (cancel) flush()
        selectionRevision++
        key.clear()
        sourceScope = null
        mutable.value = mutable.value.copy(keyRef = null, keyMissing = false)
        binding = null
    }

    @Synchronized
    fun invalidate(owner: Any) {
        if (binding === owner) {
            closeCall()
            flush()
        }
    }

    @Synchronized
    fun error(reason: String) {
        closeCall()
        flush()
        mutable.value = mutable.value.copy(status = reason)
    }

    @Synchronized
    fun publish(
        owner: Any,
        event: M17Event,
        at: M17Observation?,
        pcm: ShortArray?,
        targets: ReceivedTargetRepository,
        current: () -> Boolean,
    ) {
        if (binding !== owner || !current()) return
        val v = mutable.value
        when (event) {
            is M17Event.Link ->
                if (at != null) {
                    val ctx = event.link
                    if (ctx.encrypted) flush()
                    mutable.value =
                        v.copy(
                            current = v.current?.copy(latest = at) ?: M17Call(at, at),
                            status = if (ctx.encrypted) ctx.protection else ctx.mode,
                        )
                    ctx.fix?.let {
                        val report =
                            M17PositionReport(at.source, at.sample, at.fraction, ctx.source, it)
                        targets.event("m17", PacketOutput.Data(report))
                        targets.publish()
                    }
                }
            is M17Event.Voice ->
                if (pcm != null && at != null) {
                    val drop = audio.size >= 16
                    if (drop) audio.removeFirst()
                    audio.addLast(Speech(pcm, current))
                    mutable.value =
                        v.copy(
                            current = v.current?.copy(latest = at),
                            audioDrops = v.audioDrops + if (drop) 1 else 0,
                        )
                }
            is M17Event.Data ->
                if (at != null)
                    mutable.value =
                        v.copy(
                            current = v.current?.copy(latest = at),
                            messages = (v.messages + M17Message(at, event)).takeLast(v.limit),
                        )
            is M17Event.End -> {
                if (at != null && v.current != null)
                    mutable.value = v.copy(current = v.current.copy(latest = at))
                closeCall()
                if (event.flush) flush()
            }
            is M17Event.Rejected -> mutable.value = v.copy(rejected = v.rejected + 1)
        }
    }

    // Runs exclusively on the service audio owner. The epoch also invalidates the
    // native interpolation/ring, including already-submitted PCM after a retune.
    @Synchronized
    fun feed(handle: Long, gain: Float): Boolean {
        if (!state.value.enabled) return false
        if (playing?.invoke() == false) flush()
        NativeAudio.voiceMode(handle, true, audioEpoch)
        if (NativeAudio.queuedPcm(handle) < 5120) {
            val speech = audio.removeFirstOrNull()
            if (speech != null && speech.current()) {
                playing = speech.current
                NativeAudio.pushVoice(handle, speech.pcm, gain, audioEpoch)
            }
        }
        return true
    }

    @Synchronized fun hasAudio() = state.value.enabled && audio.isNotEmpty()
}
