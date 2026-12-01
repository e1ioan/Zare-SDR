package dev.carpathian.sdr

import dev.carpathian.sdr.core.decoders.rds.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal data class RdsState(
    val enabled: Boolean = false,
    val locked: Boolean = false,
    val station: RdsStation? = null,
    val status: String = "Off",
    val groups: Long = 0,
    val invalidBlocks: Long = 0,
    val mpxFrames: Long = 0,
    val pendingChunks: Int = 0,
    val overflows: Long = 0,
    val recoveredBits: Long = 0,
    val timingAcquisitions: Long = 0,
    val rejectedWindows: Long = 0,
    val rdsLevelDb: Float? = null,
)

/**
 * Service-owned presentation gate. No RF/audio callback ownership. Worker results and immediate
 * retune/stop clearing serialize here, before publication to Compose. Only the DSP owner offers
 * genuine 256 kHz MPX; source clocks restart per segment.
 */
class RdsCoordinator {
    private val lock = Any()
    private val mutable = MutableStateFlow(RdsState())
    internal val state = mutable.asStateFlow()
    private var revision = 0L
    private var preferenceRestored = false

    fun restorePreference(value: Boolean) =
        synchronized(lock) {
            if (!preferenceRestored) {
                preferenceRestored = true
                setEnabled(value)
            }
        }

    private var source: String? = null
    private var lastEnded: Pair<String, RdsState>? = null
    private var worker: RdsMpxWorker? = null
    private var inputIndex = 0L

    fun ticket(): Long = synchronized(lock) { revision }

    fun beginSource(id: String) =
        synchronized(lock) {
            source = id
            invalidateLocked("Searching")
            mutable.value = mutable.value.copy(overflows = 0)
        }

    fun endSource(id: String) =
        synchronized(lock) {
            if (source == id) {
                lastEnded = id to mutable.value
                source = null
                invalidateLocked("Stopped")
            }
        }

    fun setEnabled(value: Boolean) =
        synchronized(lock) {
            preferenceRestored = true
            if (mutable.value.enabled == value) return@synchronized
            mutable.value = mutable.value.copy(enabled = value)
            invalidateLocked(if (value) "Searching" else "Off")
        }

    fun invalidateSource(id: String, reason: String) =
        synchronized(lock) { if (source == id) invalidateLocked(reason, keepText = true) }

    fun invalidate(reason: String, keepText: Boolean = false) =
        synchronized(lock) { invalidateLocked(reason, keepText) }

    private fun invalidateLocked(reason: String, keepText: Boolean = false) {
        revision++
        worker?.close()
        worker = null
        inputIndex = 0
        mutable.value =
            RdsState(
                enabled = mutable.value.enabled,
                status = if (mutable.value.enabled) reason else "Off",
                overflows = mutable.value.overflows,
                station = if (keepText) mutable.value.station?.copy(stale = true) else null,
            )
    }

    /** false means disabled/stale/overflow, never a reason to stop audio. */
    fun offer(id: String, ticket: Long, data: FloatArray, count: Int): Boolean =
        synchronized(lock) {
            if (source != id || revision != ticket || !mutable.value.enabled) return false
            try {
                var active = worker
                if (active == null) {
                    lateinit var created: RdsMpxWorker
                    created = RdsMpxWorker { result ->
                        synchronized(lock) {
                            if (
                                worker === created &&
                                    revision == ticket &&
                                    source == id &&
                                    created.isCurrent(result.epoch)
                            ) {
                                mutable.value = reduceRds(mutable.value, result)
                            }
                        }
                    }
                    active = created
                    worker = created
                    created.start(id, "segment-$ticket", 0)
                }
                val next = Math.addExact(inputIndex, count.toLong())
                val accepted = active.offer(data, inputIndex, count)
                if (accepted) {
                    inputIndex = next
                    if (inputIndex / 256000 != mutable.value.mpxFrames / 256000)
                        mutable.value =
                            mutable.value.copy(
                                mpxFrames = inputIndex,
                                pendingChunks = active.pendingChunks,
                            )
                } else {
                    val overflows = mutable.value.overflows + 1
                    invalidateLocked("Queue gap; reacquiring", keepText = true)
                    mutable.value = mutable.value.copy(overflows = overflows)
                }
                accepted
            } catch (_: Exception) {
                invalidateLocked("Decoder error; reacquiring", keepText = true)
                false
            }
        }

    internal fun endedSnapshot(id: String): RdsState? =
        synchronized(lock) { lastEnded?.takeIf { it.first == id }?.second }

    internal fun snapshot() = mutable.value
}

internal fun reduceRds(previous: RdsState, result: RdsMpxWorker.RdsWorkerResult): RdsState =
    when (result) {
        is RdsMpxWorker.RdsWorkerResult.Progress ->
            previous.copy(
                recoveredBits = result.metrics.bits,
                timingAcquisitions = result.metrics.acquisitions,
                rejectedWindows = result.metrics.rejectedWindows,
                rdsLevelDb = result.metrics.narrowbandLevelDb,
            )
        is RdsMpxWorker.RdsWorkerResult.Clear ->
            previous.copy(
                locked = false,
                station = previous.station?.copy(stale = true),
                status =
                    if (result.reason == "RDS decode failure") "Decoder error" else "Searching",
                groups = 0,
                invalidBlocks = 0,
            )
        is RdsMpxWorker.RdsWorkerResult.Decoded ->
            when (val event = result.event) {
                is RdsEvent.Station ->
                    previous.copy(
                        station = completedRdsText(previous.station, event.value),
                        locked = if (event.value.stale) false else previous.locked,
                    )
                is RdsEvent.Status ->
                    previous.copy(
                        locked = event.locked,
                        groups = event.validGroups,
                        invalidBlocks = event.invalidBlocks,
                        status = if (event.locked) "Locked" else "Searching",
                        station =
                            if (event.locked) previous.station
                            else previous.station?.copy(stale = true),
                    )
            }
    }

/**
 * Assembly remains in the protocol engine. Presentation retains only completed fields; an A/B
 * toggle, partial replacement or sync loss must not erase the last full message. Never carry text
 * between PI identities. Explicit source/retune invalidation clears it.
 */
private fun completedRdsText(previous: RdsStation?, incoming: RdsStation): RdsStation {
    val old = previous?.takeIf { it.pi == incoming.pi }
    val ps = if (incoming.psComplete) incoming.ps else old?.ps
    val rt = if (incoming.radioTextComplete) incoming.radioText else old?.radioText
    val next =
        incoming.copy(
            ps = ps,
            psComplete = ps != null,
            radioText = rt,
            radioTextComplete = rt != null,
        )
    return if (previous != null && next == previous) previous else next
}

internal fun RdsState.diagnosticText(): String =
    "RDS=${status} enabled=${enabled} PI=${station?.pi?.let {"%04X".format(java.util.Locale.US,it)} ?: "--"} valid=${groups} invalid=${invalidBlocks} MPX=${mpxFrames}/256000Hz bits=${recoveredBits} syncAttempts=${timingAcquisitions} rejects=${rejectedWindows} 57kHz=${rdsLevelDb?.let {"%.1f".format(java.util.Locale.US,it)} ?: "--"}dB pending=${pendingChunks} overflow=${overflows}"
