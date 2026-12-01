package dev.carpathian.sdr

import dev.carpathian.sdr.core.signalid.SignalTarget
import dev.carpathian.sdr.core.signalid.TargetWidths
import java.io.Serializable
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlinx.coroutines.flow.MutableStateFlow

internal enum class TargetIq(val message: String?) {
    READY(null),
    STARTING("Waiting for IQ samples."),
    CHANGING("Waiting for the receiver to finish changing tuning."),
    STOPPED("IQ reception stopped."),
    DISCONNECTED("IQ receiver disconnected."),
    EOF("IQ replay ended."),
    WAV("WAV playback contains audio only."),
    UNSUPPORTED("This IQ rate cannot supply the analysis channel.");

    val receptive: Boolean
        get() = this == READY || this == CHANGING || this == STARTING
}

/** RF coordinates and lifetime of the source viewed by the picker. Epoch fences sample evidence. */
internal data class SignalTargetInput(
    val source: Long,
    val center: Long,
    val rate: Int,
    val span: Int,
    val listening: Long,
    val epoch: Long?,
    val revision: Long,
    val replaySeek: Long,
    val status: TargetIq,
    val tuningRevision: Long = 0,
) : Serializable {
    /** Identity of the captured RF band. Display and receiver-command clocks are independent. */
    fun rfChange(next: SignalTargetInput): String? =
        when {
            source != next.source -> "IQ source changed."
            replaySeek != next.replaySeek -> "IQ replay position changed."
            center != next.center || tuningRevision != next.tuningRevision -> "Receiver retuned."
            rate != next.rate || span != next.span -> "IQ sample rate or usable bandwidth changed."
            else -> null
        }

    fun invalidation(next: SignalTargetInput): String? =
        when {
            next.status != status && !next.status.receptive -> next.status.message
            rfChange(next) != null -> rfChange(next)
            !status.receptive && next.status == TargetIq.READY -> "IQ reception is available again."
            else -> null
        }

    fun fits(hz: Long, width: Int) =
        width in TargetWidths.MIN..minOf(TargetWidths.MAX, span) &&
            abs(hz - center) <= (span - width) / 2L

    fun diagnostic() =
        "source=$source center=$center rate=$rate span=$span listening=$listening epoch=$epoch revision=$revision seek=$replaySeek tuning=$tuningRevision state=$status"
}

internal interface SignalTargetHost {
    val workspace: SignalTargetWorkspace

    fun targetInput(st: RadioState): SignalTargetInput

    /** Null means the observation was accepted. On rejection keep the picker open. */
    fun identifySelection(input: SignalTargetInput, hz: Long, width: Int): SignalTargetInput?
}

/** UI-owned draft retained by the service across receiver layout and Activity recreation. */
internal class SignalTargetWorkspace {
    val entry = MutableStateFlow<Long?>(null)
    var draft: SignalTargetDraft? = null
    var recordingAnchor: SignalTargetInput? = null
        private set

    fun open(hz: Long) {
        recordingAnchor = null
        draft = null
        entry.value = hz
    }

    /** The service calls this only after the requested file source has been installed. */
    fun openRecording(input: SignalTargetInput) {
        recordingAnchor = input
        draft = null
        entry.value = input.listening
    }

    // Compose may still have the preceding receiver frame when the service opens a replay.
    fun entryFor(hz: Long?, displayedSource: Long): Long? =
        hz?.takeUnless { recordingAnchor?.let { displayedSource < it.source } == true }

    fun close() {
        entry.value = null
        draft = null
        recordingAnchor = null
    }

    fun retry(hz: Long) {
        if (draft?.target?.selected != hz) draft = null
        entry.value = hz
    }
}

internal data class SignalTargetDraft(
    val anchor: SignalTargetInput,
    val target: SignalTarget,
    val invalid: String?,
)

private val replaySeekBoundary =
    Regex("""^(?:(?:IQ|replay|SigMF)\s+)*seek(?:ing)?\b""", RegexOption.IGNORE_CASE)

/** Every gap clears evidence. Recorded RF loss does not move the replay selection. */
internal fun advanceTargetGap(
    epoch: AtomicLong,
    seek: AtomicLong,
    replay: Boolean,
    reason: String,
) {
    if (replay && replaySeekBoundary.containsMatchIn(reason.trimStart())) seek.incrementAndGet()
    epoch.incrementAndGet()
}
