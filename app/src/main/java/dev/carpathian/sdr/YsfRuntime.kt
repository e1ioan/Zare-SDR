package dev.carpathian.sdr

import android.content.SharedPreferences
import dev.carpathian.sdr.core.decoders.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal data class YsfObservation(
    val clock: IqClock,
    val hz: Long,
    val sample: Long,
    val fraction: Int,
    val wall: Long?,
    val identity: YsfIdentity,
    val frame: YsfFrame,
)

internal data class YsfCall(
    val start: YsfObservation,
    val latest: YsfObservation,
    val end: YsfObservation? = null,
)

internal data class YsfData(val at: YsfObservation, val bytes: ByteArray, val fix: YsfFix?)

internal data class YsfView(
    val enabled: Boolean = false,
    val status: String = "Off",
    val limit: Int = PACKET_HISTORY_LIMIT,
    val current: YsfCall? = null,
    val calls: List<YsfCall> = emptyList(),
    val data: List<YsfData> = emptyList(),
    val badFich: Long = 0,
    val badDch: Long = 0,
    val erasures: Long = 0,
    val audioDrops: Long = 0,
    val loss: String = "",
)

internal object YsfRuntime {
    private val mutable = MutableStateFlow(YsfView())
    val state = mutable.asStateFlow()
    @Volatile
    var ticket = 0L
        private set

    @Volatile var wake: (() -> Unit)? = null
    private var prefs: SharedPreferences? = null
    private var owner: Any? = null
    private var audioEpoch = Long.MIN_VALUE / 2

    private data class UnitPcm(val pcm: ShortArray, val current: () -> Boolean)

    private val audio = ArrayDeque<UnitPcm>()
    private var playing: (() -> Boolean)? = null
    private var between = false

    @Synchronized
    fun restore(p: SharedPreferences) {
        prefs = p
        setLimit(p.getInt(M17_HISTORY_LIMIT_KEY, PACKET_HISTORY_LIMIT), false)
    }

    @Synchronized
    fun setLimit(count: Int, persist: Boolean = true) {
        val n = count.coerceIn(1, 256)
        val v = mutable.value
        mutable.value = v.copy(limit = n, calls = v.calls.takeLast(n), data = v.data.takeLast(n))
        if (persist) M17Runtime.limit(n)
    }

    private fun flush() {
        audioEpoch++
        audio.clear()
        playing = null
        between = false
    }

    private fun closeCall(boundary: YsfObservation? = null) {
        val v = mutable.value
        val call = v.current
        mutable.value =
            v.copy(
                current = null,
                calls =
                    if (call == null) v.calls
                    else (v.calls + call.copy(end = boundary)).takeLast(v.limit),
                status = if (v.enabled) "Waiting for YSF" else "Off",
            )
    }

    @Synchronized
    fun setEnabled(on: Boolean) {
        if (on == state.value.enabled) return
        ticket++
        closeCall()
        flush()
        owner = null
        mutable.value =
            mutable.value.copy(enabled = on, status = if (on) "Waiting for YSF" else "Off")
        wake?.invoke()
    }

    @Synchronized
    fun bind(reader: Any, t: Long) {
        if (ticket != t || !state.value.enabled) return
        closeCall()
        flush()
        owner = reader
    }

    @Synchronized
    fun retire(reader: Any, cancel: Boolean) {
        if (owner !== reader) return
        closeCall()
        if (cancel) flush()
        owner = null
    }

    @Synchronized
    fun gap(reader: Any) {
        if (owner === reader) {
            closeCall()
            flush()
        }
    }

    @Synchronized
    fun error(reader: Any?, selected: Long, message: String) {
        if (owner !== reader || selected != ticket || !state.value.enabled) return
        closeCall()
        flush()
        mutable.value = mutable.value.copy(status = message)
    }

    @Synchronized
    fun loss(reader: Any, line: String) {
        if (owner === reader) mutable.value = mutable.value.copy(loss = line)
    }

    @Synchronized
    fun rejects(reader: Any, fich: Int, dch: Int, current: () -> Boolean) {
        if (owner === reader && current())
            mutable.value =
                mutable.value.let { it.copy(badFich = it.badFich + fich, badDch = it.badDch + dch) }
    }

    @Synchronized
    fun publish(
        reader: Any,
        event: YsfEvent,
        at: YsfObservation?,
        pcm: ShortArray?,
        erased: Int,
        targets: ReceivedTargetRepository,
        audioGuard: (() -> Boolean)? = null,
        current: () -> Boolean,
    ) {
        if (owner !== reader || !current()) return
        val limit = prefs?.getInt(M17_HISTORY_LIMIT_KEY, mutable.value.limit) ?: mutable.value.limit
        if (limit != mutable.value.limit) setLimit(limit, false)
        val v = mutable.value
        when (event) {
            is YsfEvent.End -> {
                closeCall(at)
                if (event.discardAudio) flush() else between = true
            }
            is YsfEvent.Frame -> {
                val observation = at ?: return
                if (between) flush()
                val f = event.fields
                val call =
                    when {
                        f.dt == 1 -> null
                        v.current != null -> v.current.copy(latest = observation)
                        f.fi == 2 -> null
                        else -> YsfCall(observation, observation)
                    }
                var drops = 0
                if (pcm != null)
                    for (i in pcm.indices step 160) {
                        if (audio.size >= 40) {
                            audio.removeFirst()
                            drops++
                        }
                        audio.addLast(
                            UnitPcm(pcm.copyOfRange(i, i + 160)) {
                                current() && audioGuard?.invoke() != false
                            }
                        )
                    }
                mutable.value =
                    v.copy(
                        current = call,
                        status = f.mode,
                        erasures = v.erasures + erased,
                        audioDrops = v.audioDrops + drops,
                    )
            }
            is YsfEvent.Data -> {
                val observation = at ?: return
                mutable.value =
                    v.copy(
                        data =
                            (v.data + YsfData(observation, event.bytes, event.fix)).takeLast(
                                v.limit
                            )
                    )
                val fix = event.fix ?: return
                val sender = event.identity.source ?: return
                if (!current()) return
                targets.event(
                    "ysf",
                    PacketOutput.Data(
                        YsfPositionReport(
                            observation.clock,
                            observation.sample,
                            observation.fraction,
                            sender,
                            fix,
                        )
                    ),
                )
                targets.publish()
            }
        }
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

internal object YsfSpeech {
    init {
        System.loadLibrary("sdr_dmr")
    }

    external fun open(): Long

    external fun decode(
        handle: Long,
        dt: Int,
        sub: Boolean,
        payload: ByteArray,
        pcm: ShortArray,
    ): Int

    external fun close(handle: Long)
}
