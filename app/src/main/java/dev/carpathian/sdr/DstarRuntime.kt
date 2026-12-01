package dev.carpathian.sdr

import android.content.SharedPreferences
import dev.carpathian.sdr.core.decoders.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal data class DstarObservation(
    val clock: IqClock,
    val hz: Long,
    val sample: Long,
    val fraction: Int,
    val wall: Long?,
    val header: DstarHeader,
)

internal data class DstarCall(
    val start: DstarObservation,
    val latest: DstarObservation,
    val lateEntry: Boolean,
    val end: DstarObservation? = null,
    val reason: String? = null,
)

internal data class DstarMessage(val at: DstarObservation, val text: String)

internal data class DstarView(
    val enabled: Boolean = false,
    val status: String = "Off",
    val limit: Int = PACKET_HISTORY_LIMIT,
    val current: DstarCall? = null,
    val calls: List<DstarCall> = emptyList(),
    val messages: List<DstarMessage> = emptyList(),
    val unread: Int = 0,
    val newPositions: Int = 0,
    val rejected: Long = 0,
    val erasures: Long = 0,
    val audioDrops: Long = 0,
    val loss: String = "",
)

internal object DstarRuntime {
    private val mutable = MutableStateFlow(DstarView())
    val state = mutable.asStateFlow()
    @Volatile
    var ticket = 0L
        private set

    @Volatile var wake: (() -> Unit)? = null
    private var owner: Any? = null
    private var prefs: SharedPreferences? = null
    private var audioEpoch = Long.MIN_VALUE / 3

    private data class UnitPcm(val pcm: ShortArray, val current: () -> Boolean)

    private val audio = ArrayDeque<UnitPcm>()
    private var playing: (() -> Boolean)? = null

    private fun flush() {
        audioEpoch++
        audio.clear()
        playing = null
    }

    @Synchronized
    fun restore(p: SharedPreferences) {
        prefs = p
        setLimit(p.getInt(M17_HISTORY_LIMIT_KEY, PACKET_HISTORY_LIMIT), false)
    }

    @Synchronized
    fun setLimit(count: Int, persist: Boolean = true) {
        val n = count.coerceIn(1, 256)
        val v = mutable.value
        mutable.value =
            v.copy(
                limit = n,
                calls = v.calls.takeLast(n),
                messages = v.messages.takeLast(n),
                unread = v.unread.coerceAtMost(n),
            )
        if (persist) M17Runtime.limit(n)
    }

    private fun close(reason: String, at: DstarObservation? = null) {
        val v = mutable.value
        val call = v.current ?: return
        mutable.value =
            v.copy(
                current = null,
                calls =
                    (v.calls + call.copy(end = at ?: call.latest, reason = reason)).takeLast(
                        v.limit
                    ),
                status = if (v.enabled) "Waiting for D-STAR" else "Off",
            )
    }

    @Synchronized
    fun setEnabled(on: Boolean) {
        if (on == state.value.enabled) return
        ticket++
        close("Decoder changed")
        flush()
        owner = null
        mutable.value =
            mutable.value.copy(enabled = on, status = if (on) "Waiting for D-STAR" else "Off")
        wake?.invoke()
    }

    @Synchronized
    fun bind(reader: Any, t: Long) {
        if (ticket != t || !state.value.enabled) return
        close("Source changed")
        flush()
        owner = reader
    }

    @Synchronized
    fun retire(reader: Any, cancel: Boolean) {
        if (owner !== reader) return
        close("Source stopped")
        if (cancel) flush()
        owner = null
    }

    @Synchronized
    fun gap(reader: Any) {
        if (owner === reader) {
            close("IQ gap")
            flush()
        }
    }

    @Synchronized
    fun error(reader: Any?, selected: Long, message: String) {
        if (owner !== reader || selected != ticket || !state.value.enabled) return
        close("Receiver error")
        flush()
        mutable.value = mutable.value.copy(status = message)
    }

    @Synchronized
    fun loss(reader: Any, line: String) {
        if (owner === reader) mutable.value = mutable.value.copy(loss = line)
    }

    @Synchronized
    fun syncOnly(reader: Any, current: () -> Boolean, bad: Boolean) {
        if (owner !== reader || !current()) return
        val v = mutable.value
        mutable.value =
            v.copy(
                rejected = v.rejected + if (bad) 1 else 0,
                status = "Sync · waiting for valid header",
            )
    }

    @Synchronized
    fun start(reader: Any, at: DstarObservation, late: Boolean, current: () -> Boolean) {
        if (owner !== reader || !current()) return
        close("New radio header", at)
        flush()
        val limit = prefs?.getInt(M17_HISTORY_LIMIT_KEY, mutable.value.limit) ?: mutable.value.limit
        if (limit != mutable.value.limit) setLimit(limit, false)
        mutable.value = mutable.value.copy(current = DstarCall(at, at, late), status = "D-STAR DV")
    }

    @Synchronized
    fun end(
        reader: Any,
        at: DstarObservation?,
        reason: String,
        cancel: Boolean,
        current: () -> Boolean,
    ) {
        if (owner !== reader || !current()) return
        close(reason, at)
        if (cancel) flush()
        mutable.value = mutable.value.copy(status = "Waiting for D-STAR")
    }

    @Synchronized
    fun frame(
        reader: Any,
        at: DstarObservation,
        pcm: ShortArray?,
        erased: Boolean,
        audioGuard: (() -> Boolean)?,
        current: () -> Boolean,
    ) {
        if (owner !== reader || !current()) return
        val v = mutable.value
        val call = v.current ?: return
        var dropped = 0
        if (pcm != null) {
            if (audio.size >= 40) {
                audio.removeFirst()
                dropped = 1
            }
            audio.addLast(UnitPcm(pcm) { current() && audioGuard?.invoke() != false })
        }
        mutable.value =
            v.copy(
                current = call.copy(latest = at),
                erasures = v.erasures + if (erased) 1 else 0,
                audioDrops = v.audioDrops + dropped,
            )
    }

    @Synchronized
    fun text(reader: Any, at: DstarObservation, msg: String, current: () -> Boolean) {
        if (owner !== reader || !current()) return
        val v = mutable.value
        mutable.value =
            v.copy(
                messages = (v.messages + DstarMessage(at, msg)).takeLast(v.limit),
                unread = (v.unread + 1).coerceAtMost(v.limit),
            )
    }

    @Synchronized
    fun position(
        reader: Any,
        at: DstarObservation,
        fix: DstarFix,
        targets: ReceivedTargetRepository,
        current: () -> Boolean,
    ) {
        if (owner !== reader || !current()) return
        val report = DstarPositionReport(at.clock, at.sample, at.fraction, at.header.my.trim(), fix)
        val previous = targets.state.value
        targets.event("dstar", PacketOutput.Data(report))
        targets.publish()
        if (targets.state.value === previous) return
        mutable.value =
            mutable.value.copy(newPositions = (mutable.value.newPositions + 1).coerceAtMost(256))
    }

    @Synchronized
    fun seen(page: Int) {
        val v = mutable.value
        if (page == 1 && v.unread != 0) mutable.value = v.copy(unread = 0)
        if (page == 2 && v.newPositions != 0) mutable.value = v.copy(newPositions = 0)
    }

    @Synchronized
    fun feed(handle: Long, gain: Float): Boolean {
        if (!mutable.value.enabled) return false
        if (playing?.invoke() == false) flush()
        NativeAudio.voiceMode(handle, true, audioEpoch)
        if (NativeAudio.queuedPcm(handle) < 5120) {
            val unit = audio.removeFirstOrNull()
            if (unit != null && unit.current()) {
                playing = unit.current
                NativeAudio.pushVoice(handle, unit.pcm, gain, audioEpoch)
            }
        }
        return true
    }

    @Synchronized fun hasAudio() = mutable.value.enabled && audio.isNotEmpty()
}
