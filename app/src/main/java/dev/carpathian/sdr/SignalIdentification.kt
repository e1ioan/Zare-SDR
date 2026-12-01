package dev.carpathian.sdr

import dev.carpathian.sdr.core.ProcessingRates
import dev.carpathian.sdr.core.signalid.ProbePlan
import dev.carpathian.sdr.core.signalid.TargetWidths
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.LockSupport
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlinx.coroutines.flow.MutableStateFlow

internal data class IdentifyView(
    val token: Long,
    val target: Long,
    val source: Long?,
    val revision: Long,
    val generation: Long?,
    val message: String,
    val card: SignalCard? = null,
    val working: Boolean = false,
    val input: SignalTargetInput? = null,
    val spectrumWidth: Int? = null,
    val observedSamples: Long = 0,
    val gaps: Int = 0,
)

/** Only the latest request may publish. One owner per service, with a single replacement slot. */
internal class SignalIdentification(private val radio: RadioController) : SignalTargetHost {
    override val workspace = SignalTargetWorkspace()

    private data class Job(
        val token: Long,
        val session: ReceiverSession,
        val plan: ProbePlan,
        val input: SignalTargetInput,
        val done: CountDownLatch = CountDownLatch(1),
    )

    private val serial = AtomicLong()
    private val lock = Any()
    val state = MutableStateFlow<IdentifyView?>(null)
    private var pending: Job? = null
    private var active: Job? = null
    private var route: PoolRoute<Long>? = null
    private var owner = false

    override fun targetInput(st: RadioState): SignalTargetInput {
        val s = radio.session
        val epoch = s?.displayEpoch?.get()
        val rate = st.config.sampleRate
        val status =
            when {
                RadioService.player.state.value.active -> TargetIq.WAV
                !st.running &&
                    listOf("unplug", "detach", "disconnect").any { st.status.contains(it, true) } ->
                    TargetIq.DISCONNECTED
                st.replay &&
                    (st.status == "Replay complete" ||
                        s?.identifyEnding == true && s.alive.get()) -> TargetIq.EOF
                !st.running || s == null || !s.alive.get() || s.identifyEnding -> TargetIq.STOPPED
                s.id != st.sourceId ||
                    s.centerHz.get() != st.config.frequencyHz ||
                    s.requestedCenter.get() != 0L -> TargetIq.CHANGING
                s.requestedGain.get() != null -> TargetIq.STARTING
                !supportedRate(rate) -> TargetIq.UNSUPPORTED
                st.samples == 0L -> TargetIq.STARTING
                else -> TargetIq.READY
            }
        return SignalTargetInput(
            st.sourceId,
            st.config.frequencyHz,
            rate,
            st.usableBandwidthHz,
            st.config.frequencyHz + st.channelOffsetHz,
            epoch,
            radio.channelCommandRevision.get(),
            s?.targetReplaySeek?.get() ?: 0L,
            status,
            s?.targetTuningRevision?.get() ?: 0L,
        )
    }

    private fun supportedRate(rate: Int) =
        rate >= ProcessingRates.AUDIO &&
            ProcessingRates.converts(
                rate / ProcessingRates.fskStride(rate),
                ProcessingRates.AUDIO,
                161,
            )

    override fun identifySelection(
        input: SignalTargetInput,
        hz: Long,
        width: Int,
    ): SignalTargetInput? =
        synchronized(radio) {
            val now = targetInput(radio.state.value)
            if (
                input.invalidation(now) != null ||
                    now.status != TargetIq.READY ||
                    !now.fits(hz, width)
            )
                return@synchronized now
            // RF identity is fixed for the request; individual blocks carry their own continuity.
            if (submit(hz, width, now)) null else targetInput(radio.state.value)
        }

    fun identify(target: Long, width: Int? = null) {
        synchronized(radio) { submit(target, width, null) }
    }

    fun captureSpectrum(target: Long, width: Int? = null) {
        synchronized(radio) {
            val input = targetInput(radio.state.value)
            val available =
                (input.span - 2 * abs(target - input.center))
                    .coerceIn(0, Int.MAX_VALUE.toLong())
                    .toInt()
            submit(
                target,
                minOf(width ?: TargetWidths.fallback(target, input.span), available)
                    .coerceAtLeast(TargetWidths.MIN),
                null,
                true,
            )
        }
    }

    private fun submit(
        target: Long,
        width: Int?,
        inspected: SignalTargetInput?,
        spectrumOnly: Boolean = false,
    ): Boolean {
        val st = radio.state.value
        val s = radio.session
        val bandwidth = inspected?.span ?: st.usableBandwidthHz
        val p =
            ProbePlan(
                inspected?.rate ?: st.config.sampleRate,
                inspected?.center ?: st.config.frequencyHz,
                target,
                bandwidth,
                width ?: TargetWidths.fallback(target, bandwidth),
                spectrumOnly,
            )
        val input = targetInput(st)
        val generation = input.epoch
        synchronized(lock) {
            if (inspected != null && inspected.rfChange(input) != null) return false
            val reason =
                when {
                    spectrumOnly && input.status != TargetIq.READY ->
                        input.status.message ?: "Start an IQ source or inspect a Library recording."
                    spectrumOnly && p.wideFeatures ->
                        "This width provides power only. Capture a narrower channel for a spectrogram."
                    RadioService.player.state.value.active ->
                        "WAV playback contains audio only. Signal ID needs IQ."
                    s == null || !st.running || !s.alive.get() || s.identifyEnding ->
                        "Start an IQ receiver or play a SigMF recording."
                    !supportedRate(p.rate) ->
                        "The recorded IQ rate cannot supply the 64 kS/s analysis channel."
                    generation == null || input.status != TargetIq.READY ->
                        input.status.message ?: "Waiting for IQ samples."
                    abs(target - p.center) > p.bandwidth / 2L ->
                        "The selected frequency is outside the usable IQ span."
                    p.selectedWidth !in TargetWidths.MIN..minOf(TargetWidths.MAX, p.bandwidth) ||
                        2 * abs(target - p.center) + p.selectedWidth > p.bandwidth ->
                        "The selected channel crosses the usable IQ band edge."
                    else -> null
                }
            if (inspected != null && reason != null) return false
            val token = serial.incrementAndGet()
            val rev = inspected?.revision ?: radio.channelCommandRevision.get()
            pending?.done?.countDown()
            pending = null
            route?.stop()
            state.value =
                IdentifyView(
                    token,
                    target,
                    s?.id,
                    rev,
                    generation,
                    reason ?: "Listening",
                    card =
                        state.value
                            ?.takeIf {
                                spectrumOnly && it.spectrumWidth != null && it.target == target
                            }
                            ?.card,
                    spectrumWidth = p.selectedWidth.takeIf { spectrumOnly },
                    working = reason == null,
                    input = input,
                )
            if (reason != null || s == null || generation == null) return false
            pending = Job(token, s, p, input)
            if (!owner) {
                owner = true
                thread(name = "zare-signal-id", isDaemon = true) { work() }
            }
            return true
        }
    }

    fun dismiss() =
        synchronized(lock) {
            serial.incrementAndGet()
            pending?.done?.countDown()
            pending = null
            route?.stop()
            state.value = null
        }

    /** A source boundary stops a request but keeps its presentation and any sealed evidence. */
    fun invalidate(s: ReceiverSession, reason: String = "IQ source changed.") =
        synchronized(lock) {
            val view = state.value
            if (view?.source == s.id && view.working) {
                serial.incrementAndGet()
                pending?.done?.countDown()
                pending = null
                route?.stop()
                state.value = view.copy(working = false, message = reason)
            }
        }

    fun inputChanged(s: ReceiverSession) =
        synchronized(lock) { if (active?.session === s) route?.signalControl() }

    fun end(s: ReceiverSession, fence: PoolRoute.Fence?, natural: Boolean) {
        val wait =
            synchronized(lock) {
                s.identifyEnding = true
                if (pending?.session === s) {
                    val job = pending!!
                    pending = null
                    job.done.countDown()
                    if (state.value?.token == job.token)
                        state.value =
                            state.value?.copy(
                                message = "IQ source ended before Signal ID attached.",
                                working = false,
                            )
                }
                if (active?.session === s) {
                    if (natural) route?.requestEnd(fence)
                    else {
                        invalidate(s, "IQ reception stopped.")
                        route?.stop()
                    }
                    active?.done
                } else {
                    if (!natural) invalidate(s, "IQ reception stopped.")
                    null
                }
            }
        wait?.await()
    }

    /** Historical evidence stays readable. Activation requires a current, matching RF source. */
    fun canActivate(view: IdentifyView) = activationReason(view) == null

    fun activationReason(view: IdentifyView): String? {
        val card = view.card ?: return "Signal ID has no completed observation."
        val input = view.input ?: return "The original IQ context is unavailable."
        val st = radio.state.value
        val now = targetInput(st)
        if (
            state.value?.token != view.token ||
                state.value?.card !== card ||
                view.target != card.plan.target
        )
            return "The selected observation changed."
        if (now.status != TargetIq.READY) return now.status.message
        input.rfChange(now)?.let {
            return it
        }
        if (st.config.sampleRate != card.plan.rate || st.usableBandwidthHz != card.plan.bandwidth)
            return "IQ sample rate or usable bandwidth changed."
        return null
    }

    private fun changeReason(j: Job): String? {
        val st = radio.state.value
        val s = j.session
        return when {
            radio.session !== s || st.sourceId != s.id -> "IQ source changed."
            !s.alive.get() || !st.running -> "IQ reception stopped."
            s.targetReplaySeek.get() != j.input.replaySeek -> "IQ replay position changed."
            s.targetTuningRevision.get() != j.input.tuningRevision ||
                s.centerHz.get() != j.plan.center ||
                st.config.frequencyHz != j.plan.center -> "Receiver retuned."
            st.config.sampleRate != j.plan.rate || st.usableBandwidthHz != j.plan.bandwidth ->
                "IQ sample rate or usable bandwidth changed."
            else -> null
        }
    }

    private fun valid(j: Job) = serial.get() == j.token && changeReason(j) == null

    private fun work() {
        while (true) {
            val j =
                synchronized(lock) {
                    val next = pending
                    if (next == null) {
                        owner = false
                        return
                    }
                    pending = null
                    active = next
                    next
                }
            var card: SignalCard? = null
            var error: String? = null
            val start = System.nanoTime()
            var lastProgress = start
            var reported = 0L
            var reportedGaps = 0
            lateinit var r: PoolRoute<Long>
            try {
                r =
                    PoolRoute(
                        "signal-id",
                        { if (valid(j)) j.token else null },
                        { _ ->
                            SignalIdReader(
                                j.session.wp1.handle,
                                j.plan,
                                j.session.wp1.sliceSize,
                                j.input.revision,
                                progress = { samples, gaps ->
                                    val now = System.nanoTime()
                                    if (samples > reported) lastProgress = now
                                    if (
                                        samples - reported >= j.plan.rate / 4 ||
                                            gaps != reportedGaps
                                    ) {
                                        reported = samples
                                        reportedGaps = gaps
                                        synchronized(lock) {
                                            if (
                                                state.value?.token == j.token &&
                                                    serial.get() == j.token
                                            )
                                                state.value =
                                                    state.value?.copy(
                                                        observedSamples = samples,
                                                        gaps = gaps,
                                                        message = "Listening",
                                                    )
                                        }
                                    }
                                },
                            ) { c ->
                                card = c
                                r.stop()
                            }
                        },
                        { generation, center ->
                            valid(j) && j.session.isPoolInputCurrent(generation, center)
                        },
                        { error = it },
                    )
                synchronized(lock) {
                    route = r
                    if (j.session.identifyEnding || !valid(j)) r.stop()
                }
                r.startOnOwner()
                try {
                    while (!r.isClosed) {
                        if (serial.get() != j.token || changeReason(j) != null) {
                            r.stop()
                            error = changeReason(j)
                        }
                        if (card == null && System.nanoTime() - lastProgress > 9_000_000_000L) {
                            error = "IQ source stalled before enough samples arrived."
                            r.stop()
                        }
                        if (card == null && System.nanoTime() - start > 30_000_000_000L) {
                            error =
                                "Timed out waiting for five seconds of usable IQ. Identify again."
                            r.stop()
                        }
                        val seq = r.outputSequence()
                        if (!r.poll() && !r.isClosed && !r.awaitOutput(seq, 100))
                            LockSupport.parkNanos(2_000_000)
                    }
                } finally {
                    r.closeOnOwner()
                }
            } catch (e: Exception) {
                error = e.message ?: "Signal ID failed"
            } finally {
                synchronized(lock) {
                    if (serial.get() == j.token && state.value?.token == j.token) {
                        val c = card.takeIf { valid(j) && error == null }
                        state.value =
                            state.value?.copy(
                                working = false,
                                card = c ?: state.value?.card.takeIf { j.plan.spectrumOnly },
                                observedSamples = c?.totalObserved ?: state.value!!.observedSamples,
                                gaps = c?.gaps ?: state.value!!.gaps,
                                message =
                                    if (c != null) ""
                                    else error ?: "IQ source ended before usable samples arrived.",
                            )
                    }
                    active = null
                    route = null
                    j.done.countDown()
                }
            }
        }
    }
}
