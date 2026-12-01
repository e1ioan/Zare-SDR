package dev.carpathian.sdr.core.decoders.voice

import dev.carpathian.sdr.core.decoders.IqWorkerRuntime
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** v9 bounded host. Acquisition only copies/offers; the backend/handle live on this thread. */
class VoiceHost(
    private val factory: (VoiceSource, Long, Long) -> VoiceBackend,
    private val runtime: IqWorkerRuntime = object : IqWorkerRuntime {},
    private val beforePublish: (() -> Unit)? = null,
    private val externalCodec: ExternalSpeechCodec? = null,
) : AutoCloseable {
    companion object {
        const val API_VERSION = 14
        const val EVENT_CAPACITY = 64
        const val DATA_CAPACITY = 64
        const val MAX_DATA_BATCH = 64
        const val CAPACITY = 8
        const val MAX_COMPLEX = 16384
        const val AUDIO_CAPACITY = 18
    }

    private class Block {
        val data = ByteArray(MAX_COMPLEX * 2)
        var bytes = 0
        var first = 0L
        var revision = 0L
        lateinit var source: VoiceSource
    }

    private data class Speech(val frame: VoiceFrame, val at: Long)

    private val lock = Any()
    private val pool = ArrayBlockingQueue<Block>(CAPACITY + 2)
    private val queue = ArrayBlockingQueue<Block>(CAPACITY)
    private val audio = ArrayDeque<Speech>()
    private val history = ArrayDeque<VoiceCall>()
    private val callEvents = ArrayDeque<VoiceCallEvent>()
    private var reviewEpoch = 0L

    fun reviewTicket() = synchronized(lock) { reviewEpoch }

    private val dataOutput = VoiceDataOutput()
    private var sourceFirst = 0L
    private val activeCalls = arrayOfNulls<VoiceCallEvent>(2)
    private var eventSequence = 0L
    private var eventDrops = 0L
    private var eventThrough = 0L
    private var cryptoStatus = emptyList<VoiceCryptoStatus>()
    private val signalHistory = DmrSignalHistory()
    private var diagnostics = VoiceDecoderStats()
    private var retiredDiagnostics = VoiceDecoderStats()
    private var retiredSegment: VoiceRetiredSegment? = null
    private var publishedDiagnosticsSource: VoiceSource? = null
    private var publishedDiagnosticsThrough = 0L
    private var discardedIqBlocks = 0L
    private var discardedIqComplex = 0L
    private var slots = emptyList<VoiceCall>()
    private var rawSlots = emptyList<VoiceCall>()
    private var workerStarted = false
    private var minAudioSample = 0L
    private var inputGeneration: Long? = null
    private var monitorDescription: String? = null
    private val lastSeen = longArrayOf(-1, -1)
    private var enabled = false
    private var closed = false
    private var pooled = false
    private var poolTicket = 0L
    private var poolWake: (() -> Unit)? = null
    private var poolTask: (() -> Unit)? = null
    private var poolCurrent: (() -> Boolean)? = null
    private var finishing = false
    private var finished = false
    private var revision = 0L
    private var audioEpoch = 0L
    private var sourceId: String? = null
    private var source: VoiceSource? = null
    private var next: Long? = null
    private var options = VoiceOptions()
    private val keys = VoiceKeySelection()

    /**
     * Caller retains its input buffer and should wipe it after this returns. Any attempt replaces
     * the previous selection; unsupported/invalid input retains no bytes. Loading is allowed before
     * enabling. Scope to the newly selected channel before offering IQ.
     */
    fun loadKey(spec: VoiceKeySpec, bytes: ByteArray): VoiceKeyStatus =
        synchronized(lock) {
            check(!closed) { "DMR host closed" }
            keys.load(spec, bytes)
            options = options.copy(ignorePrivacyMute = false)
            resetLocked(
                if (
                    spec.algorithm == VoiceKeySpec.MOTOROLA_BP &&
                        keys.status.state == VoiceKeyLoadState.LOADED
                )
                    "BP key selected · waiting for protected voice"
                else "Key selection changed · waiting for call header",
                VoiceCallEventReason.KEY_CHANGED,
            )
            keys.status
        }

    /** Compatibility entry point for the existing session-key UI. */
    fun setAesKey(channelHz: Long, keyId: Int, bytes: ByteArray) {
        loadKey(VoiceKeySpec(VoiceKeySpec.AES_256, keyId, channelHz), bytes)
    }

    fun clearKey() =
        synchronized(lock) {
            keys.clear()
            options = options.copy(ignorePrivacyMute = false)
            resetLocked(
                if (enabled) "Key removed · waiting for IQ" else "Off",
                VoiceCallEventReason.KEY_CHANGED,
            )
        }

    fun clearAesKey() = clearKey()

    fun keyStatus(): VoiceKeyStatus = synchronized(lock) { keys.status }

    private fun keyed(f: VoiceFrame): Boolean = keys.isKeyed(f)

    private fun permitted(f: VoiceFrame): Boolean =
        (f.externalGeneration == null || externalCodec?.generation == f.externalGeneration) &&
            (f.call.privacy == VoicePrivacy.CLEAR ||
                keyed(f) ||
                (f.call.privacy == VoicePrivacy.PROTECTED &&
                    options.ignorePrivacyMute &&
                    f.privacyOverride))

    private var monitor: Pair<Int, Long>? = null
    private var monitorAt = 0L
    private var monitorKeyed = false
    private var status = "Off"
    private var failure: String? = null
    private var offered = 0L
    private var accepted = 0L
    private var overflow = 0L
    private var stale = 0L
    private var gaps = 0L
    private var audioDrops = 0L
    private var highWater = 0
    private var wall = 0L
    private var cpu = 0L
    private var duration = 0L

    init {
        repeat(CAPACITY + 2) { pool.add(Block()) }
    }

    private fun ensureWorker() {
        if (workerStarted) return
        workerStarted = true
        thread(name = "zare-dmr-iq", isDaemon = true) {
            var backend: VoiceBackend? = null
            var seen = -1L
            try {
                runCatching { runtime.onThreadStart() }
                while (true) {
                    val task = synchronized(lock) { poolTask.also { poolTask = null } }
                    if (task != null) {
                        try {
                            backend?.close()
                        } finally {
                            backend = null
                            task()
                        }
                        continue
                    }
                    val b = queue.poll(10, TimeUnit.MILLISECONDS)
                    if (b == null) {
                        val control =
                            synchronized(lock) {
                                Triple(closed, revision, finishing && !finished && queue.isEmpty())
                            }
                        if (control.first) break
                        if (seen != control.second) {
                            backend?.close()
                            backend = null
                            seen = control.second
                        }
                        if (control.third) {
                            val reviewAtFinish = reviewTicket()
                            val terminal =
                                backend?.finishBatch(seen)?.copy(reviewEpoch = reviewAtFinish)
                            beforePublish?.invoke()
                            synchronized(lock) {
                                if (!closed && revision == seen && finishing) {
                                    publishTerminal(terminal, seen)
                                } else {
                                    dataOutput.reject(terminal?.data?.size ?: 0)
                                }
                            }
                        }
                        continue
                    }
                    try {
                        if (
                            !synchronized(lock) {
                                val current = !closed && enabled && b.revision == revision
                                if (!current) discardIqLocked(b)
                                current
                            }
                        )
                            continue
                        if (seen != b.revision || backend == null) {
                            backend?.close()
                            backend = factory(b.source, b.first, b.revision)
                            configure(backend, b.source, b.revision)
                            seen = b.revision
                        }
                        val started = runtime.now()
                        val cpuStart = runtime.cpuNanos()
                        val reviewAtStart = reviewTicket()
                        backend.setShowUnverifiedFrames(options().showUnverifiedFrames)
                        val batch =
                            backend
                                .process(b.data, b.bytes, b.first, b.revision)
                                .copy(reviewEpoch = reviewAtStart)
                        val elapsed = runtime.now() - started
                        val cpuEnd = runtime.cpuNanos()
                        beforePublish?.invoke()
                        synchronized(lock) {
                            if (!closed && enabled && revision == b.revision) {
                                wall += elapsed
                                cpu +=
                                    if (cpuStart != null && cpuEnd != null)
                                        (cpuEnd - cpuStart).coerceAtLeast(0)
                                    else 0
                                duration +=
                                    (b.bytes / 2) * 1_000_000_000L / b.source.clock.sampleRate
                                publish(batch, b.source, b.first + b.bytes / 2, b.revision)
                            } else {
                                stale += batch.frames.size
                                dataOutput.reject(batch.data.size)
                                discardIqLocked(b)
                            }
                        }
                    } catch (error: Throwable) {
                        synchronized(lock) {
                            discardIqLocked(b)
                            if (revision == b.revision) {
                                failure = error.javaClass.simpleName.take(80)
                                resetLocked(
                                    "Decoder failed · stop and retry",
                                    VoiceCallEventReason.FAILURE,
                                )
                            }
                        }
                        backend?.close()
                        backend = null
                    } finally {
                        pool.offer(b)
                    }
                }
            } catch (error: Throwable) {
                synchronized(lock) {
                    failure = error.javaClass.simpleName.take(80)
                    resetLocked("Voice worker failed", VoiceCallEventReason.FAILURE)
                }
            } finally {
                try {
                    backend?.close()
                } finally {
                    synchronized(lock) {
                        workerStarted = false
                        if (poolTask != null) ensureWorker()
                    }
                }
            }
        }
    }

    private fun configure(backend: VoiceBackend, input: VoiceSource, ticket: Long) {
        backend.configure(synchronized(lock) { options })
        val key =
            synchronized(lock) { if (ticket == revision) keys.copyFor(input.channelHz) else null }
        if (key != null) {
            try {
                backend.configureKey(key.first, key.second, key.third)
            } finally {
                key.third.fill(0)
            }
        }
    }

    /** Schedule the pool reader on the existing decoder owner, after closing legacy IQ. */
    fun runPoolReader(task: () -> Unit) =
        synchronized(lock) {
            check(!closed && poolTask == null)
            poolTask = task
            ensureWorker()
        }

    /** A nonblocking control wake for the current pooled source. */
    fun setPoolWake(id: String, wake: (() -> Unit)?) =
        synchronized(lock) { if (sourceId == id) poolWake = wake }

    fun pooledTicket(id: String): Long? =
        synchronized(lock) {
            poolTicket.takeIf { pooled && !closed && enabled && failure == null && sourceId == id }
        }

    fun openPoolEpoch(
        id: String,
        ticket: Long,
        input: VoiceSource,
        first: Long,
        current: () -> Boolean,
    ): Pair<Long, NativeDmrBackend>? {
        val epochRevision =
            synchronized(lock) {
                if (pooledTicket(id) != ticket || finished || !current()) return null
                if (keys.channel != null && keys.channel != input.channelHz) keys.clear()
                resetLocked("Receiving DMR", keepPoolTicket = true)
                source = input
                sourceFirst = first
                poolCurrent = current
                revision
            }
        val backend =
            NativeDmrBackend(
                input,
                first,
                epochRevision,
                pooled = true,
                externalCodec = externalCodec,
            )
        try {
            configure(backend, input, epochRevision)
        } catch (error: Throwable) {
            backend.close()
            throw error
        }
        return epochRevision to backend
    }

    fun publishPoolBatch(
        ticket: Long,
        batch: VoiceBatch,
        input: VoiceSource,
        first: Long,
        through: Long,
        elapsed: Long,
        cpuElapsed: Long,
    ) =
        synchronized(lock) {
            ++offered
            if (!closed && enabled && ticket == revision && poolCurrent?.invoke() == true) {
                ++accepted
                wall += elapsed
                cpu += cpuElapsed
                duration += (through - first) * 1_000_000_000L / input.clock.sampleRate
                next = through
                publish(batch, input, through, ticket)
            } else {
                stale += batch.frames.size
                dataOutput.reject(batch.data.size)
                ++discardedIqBlocks
                discardedIqComplex += through - first
            }
        }

    private fun poolGapLocked() {
        if (poolCurrent == null) return
        ++gaps
        // A queued START/UPDATE from a retired pool epoch may not start a recording.
        // resetLocked still emits endings for calls the recorder already received.
        callEvents.removeAll { it.call.revision == revision }
        resetLocked(
            "Pooled IQ discontinuity",
            VoiceCallEventReason.INPUT_GAP,
            keepPoolTicket = true,
        )
    }

    private fun checkPoolCurrency() {
        if (poolCurrent?.invoke() == false) poolGapLocked()
    }

    fun poolGap(id: String, ticket: Long) =
        synchronized(lock) { if (pooledTicket(id) == ticket) poolGapLocked() }

    fun finishPool(
        id: String,
        ticket: Long?,
        epochRevision: Long?,
        terminal: VoiceBatch?,
    ): Boolean =
        synchronized(lock) {
            if (
                closed ||
                    !pooled ||
                    sourceId != id ||
                    (ticket != null && pooledTicket(id) != ticket)
            )
                return false
            if (finished) return true
            if (options.ignorePrivacyMute) {
                options = options.copy(ignorePrivacyMute = false)
                resetLocked(
                    "Source stopped",
                    VoiceCallEventReason.SOURCE_STOPPED,
                    keepPoolTicket = true,
                )
            }
            checkPoolCurrency()
            val currentTerminal = if (revision == epochRevision) terminal else null
            dataOutput.reject((terminal?.data?.size ?: 0) - (currentTerminal?.data?.size ?: 0))
            publishTerminal(currentTerminal, revision)
            true
        }

    fun failPool(id: String, reason: String) =
        synchronized(lock) {
            if (!closed && pooled && sourceId == id) {
                failure = reason.take(80)
                resetLocked("Decoder failed · stop and retry", VoiceCallEventReason.FAILURE)
            }
        }

    private fun publishTerminal(terminal: VoiceBatch?, ticket: Long) {
        terminal?.diagnostics?.let { diagnostics = it }
        if (terminal != null) publishData(terminal, source, eventThrough, ticket)
        for (e in terminal?.events.orEmpty()) {
            publishEvent(
                if (e.reason == VoiceCallEventReason.END_OF_INPUT)
                    e.copy(sample = eventThrough, third = 0, boundaryExclusive = true)
                else e,
                source,
                eventThrough,
                ticket,
            )
        }
        endCalls(VoiceCallEventReason.END_OF_INPUT)
        finished = true
        status = if (enabled) "Source ended · speech draining" else "Off"
    }

    private fun flushAudio() {
        audio.clear()
        monitor = null
        monitorKeyed = false
        monitorDescription = null
        ++audioEpoch
    }

    private fun clearDataLocked() = dataOutput.clear()

    private fun addStats(a: VoiceDecoderStats, b: VoiceDecoderStats) =
        VoiceDecoderStats(
            received = a.received + b.received,
            suppressed = a.suppressed + b.suppressed,
            emitted = a.emitted + b.emitted,
            concealed = a.concealed + b.concealed,
            crcFailures = a.crcFailures + b.crcFailures,
            signalingFailures = a.signalingFailures + b.signalingFailures,
            callStarts = a.callStarts + b.callStarts,
            outputDrops = a.outputDrops + b.outputDrops,
            privacyHeaders = a.privacyHeaders + b.privacyHeaders,
            privacyFailures = a.privacyFailures + b.privacyFailures,
            decrypted = a.decrypted + b.decrypted,
            cryptoWithheld = a.cryptoWithheld + b.cryptoWithheld,
        )

    private fun discardIqLocked(b: Block) {
        ++discardedIqBlocks
        discardedIqComplex += b.bytes / 2
    }

    private fun resetLocked(
        reason: String,
        eventReason: VoiceCallEventReason = VoiceCallEventReason.RESET,
        keepPoolTicket: Boolean = false,
    ) {
        if (!keepPoolTicket) {
            ++poolTicket
            poolWake?.invoke()
        }
        poolCurrent = null
        endCalls(eventReason)
        eventThrough = 0
        clearDataLocked()
        dataOutput.retire()
        sourceFirst = 0
        cryptoStatus = emptyList()
        publishedDiagnosticsSource?.let { last ->
            retiredDiagnostics = addStats(retiredDiagnostics, diagnostics)
            retiredSegment =
                VoiceRetiredSegment(
                    revision,
                    last,
                    publishedDiagnosticsThrough,
                    reason.take(180),
                    diagnostics,
                )
        }
        publishedDiagnosticsSource = null
        publishedDiagnosticsThrough = 0L
        ++revision
        while (true) {
            val b = queue.poll() ?: break
            discardIqLocked(b)
            pool.offer(b)
        }
        flushAudio()
        signalHistory.clear()
        diagnostics = VoiceDecoderStats()
        slots = emptyList()
        rawSlots = emptyList()
        minAudioSample = 0L
        inputGeneration = null
        lastSeen.fill(-1)
        source = null
        next = null
        finishing = false
        finished = false
        status = reason
    }

    fun setEnabled(value: Boolean) =
        synchronized(lock) {
            if (closed) return@synchronized
            if (value) ensureWorker()
            if (!value) {
                options = options.copy(ignorePrivacyMute = false)
                keys.clear()
            }
            if (enabled != value) {
                enabled = value
                failure = null
                resetLocked(if (value) "Waiting for IQ" else "Off", VoiceCallEventReason.DISABLED)
            }
        }

    fun beginSource(id: String, usePool: Boolean = false) =
        synchronized(lock) {
            options = options.copy(ignorePrivacyMute = false)
            sourceId = id
            poolWake = null
            pooled = usePool
            failure = null
            resetLocked(
                if (enabled) "Waiting for IQ" else "Off",
                VoiceCallEventReason.SOURCE_CHANGED,
            )
        }

    fun invalidate(reason: String) =
        synchronized(lock) { resetLocked(if (enabled) reason else "Off") }

    fun endSource(id: String, natural: Boolean) =
        synchronized(lock) {
            if (sourceId == id) {
                if (options.ignorePrivacyMute) {
                    options = options.copy(ignorePrivacyMute = false)
                    resetLocked(
                        if (enabled) "Source stopped" else "Off",
                        VoiceCallEventReason.SOURCE_STOPPED,
                    )
                }
                if (natural) {
                    finishing = true
                    status = if (enabled) "Finishing source" else "Off"
                } else {
                    resetLocked(
                        if (enabled) "Source stopped" else "Off",
                        VoiceCallEventReason.SOURCE_STOPPED,
                    )
                    sourceId = null
                    poolWake = null
                }
            }
        }

    fun ticket() = synchronized(lock) { revision }

    fun setOptions(value: VoiceOptions) =
        synchronized(lock) {
            val chosen =
                value.copy(
                    ignorePrivacyMute = enabled && value.ignorePrivacyMute,
                    allowInvalidNmeaChecksum = false,
                )
            if (chosen != options) {
                if (chosen.showUnverifiedFrames != options.showUnverifiedFrames) ++reviewEpoch
                val reviewOnly =
                    chosen.copy(showUnverifiedFrames = options.showUnverifiedFrames) == options
                if (!chosen.showUnverifiedFrames) dataOutput.clearReview()
                if (reviewOnly) {
                    options = chosen
                    return@synchronized
                }
                val privacyChanged = chosen.ignorePrivacyMute != options.ignorePrivacyMute
                options = chosen
                if (privacyChanged) resetLocked("Waiting for IQ")
                minAudioSample = next ?: 0L
                flushAudio()
            }
        }

    fun options() = synchronized(lock) { options }

    fun clearHistory() = synchronized(lock) { history.clear() }

    fun offer(
        id: String,
        ticket: Long,
        iq: ByteArray,
        count: Int,
        first: Long,
        input: VoiceSource,
    ): Boolean =
        synchronized(lock) {
            ++offered
            if (
                closed ||
                    !enabled ||
                    pooled ||
                    failure != null ||
                    finishing ||
                    sourceId != id ||
                    ticket != revision
            ) {
                ++stale
                return false
            }
            if (
                // VoiceSource validates the shared frontend's supported rates.
                // CU8 is an encoding adapter, not a separate rate capability.
                count !in 1..MAX_COMPLEX ||
                    count > iq.size / 2 ||
                    first < 0 ||
                    first > Long.MAX_VALUE - count
            )
                return false
            if (keys.channel != null && keys.channel != input.channelHz) keys.clear()
            if (source != input || (next != null && first != next)) {
                if (source != null) ++gaps
                resetLocked(
                    "Receiving DMR",
                    if (source != input) VoiceCallEventReason.SOURCE_CHANGED
                    else VoiceCallEventReason.INPUT_GAP,
                )
                source = input
                sourceFirst = first
            }
            var b = pool.poll()
            if (b == null || queue.remainingCapacity() == 0) {
                b?.let { pool.offer(it) }
                ++overflow
                resetLocked("Input overflow · reacquiring", VoiceCallEventReason.INPUT_OVERFLOW)
                source = input
                sourceFirst = first
                b = pool.poll() ?: return false
            }
            b.bytes = count * 2
            b.first = first
            b.source = input
            b.revision = revision
            iq.copyInto(b.data, 0, 0, b.bytes)
            if (!queue.offer(b)) {
                pool.offer(b)
                ++overflow
                return false
            }
            ++accepted
            highWater = maxOf(highWater, queue.size)
            next = first + count
            true
        }

    private fun publish(batch: VoiceBatch, input: VoiceSource, end: Long, ticket: Long) {
        if (batch.inputGeneration != null && batch.inputGeneration != inputGeneration) {
            clearDataLocked()
            signalHistory.endInputForm()
            inputGeneration = batch.inputGeneration
            flushAudio()
            rawSlots = emptyList()
            slots = emptyList()
            lastSeen.fill(-1)
        }
        batch.diagnostics?.let {
            diagnostics = it
            publishedDiagnosticsSource = input
            publishedDiagnosticsThrough = end
        }
        signalHistory.observe(batch.signalling, input.clock.sampleRate)
        eventThrough = end
        publishData(batch, input, end, ticket)
        cryptoStatus = batch.crypto.take(2)
        for (e in batch.events) publishEvent(e, input, end, ticket)
        if (monitor != null && end - monitorAt > input.clock.sampleRate) flushAudio()
        val previous = rawSlots
        rawSlots = batch.slots.take(2)
        slots =
            rawSlots.map { row ->
                val i = row.slot - 1
                if (
                    i in 0..1 &&
                        (previous.getOrNull(i) != row ||
                            batch.frames.any {
                                it.source == input &&
                                    it.call.slot == row.slot &&
                                    it.call.radio == row.radio &&
                                    it.call.destination == row.destination &&
                                    permitted(it) &&
                                    it.sample < end
                            })
                )
                    lastSeen[i] = end
                if (i !in 0..1 || lastSeen[i] < 0 || end - lastSeen[i] > input.clock.sampleRate)
                    row.copy(
                        radio = null,
                        destination = null,
                        color = null,
                        group = null,
                        privacy = VoicePrivacy.UNKNOWN,
                    )
                else row
            }
        val activeSlot = monitor?.first
        if (
            !options.ignorePrivacyMute &&
                !monitorKeyed &&
                slots.any { it.slot == activeSlot && it.privacy == VoicePrivacy.PROTECTED }
        )
            flushAudio()
        for (f in batch.frames) {
            if (f.source != input || !permitted(f) || f.sample < 0 || f.sample >= end) {
                ++stale
                continue
            }
            if (
                (f.call.privacy == VoicePrivacy.CLEAR || keyed(f)) &&
                    history.none {
                        it.slot == f.call.slot &&
                            it.callId == f.call.callId &&
                            it.revision == f.call.revision
                    }
            ) {
                if (history.size == 100) history.removeFirst()
                history.addLast(f.call)
            }
            if (
                !options.ignorePrivacyMute &&
                    !keyed(f) &&
                    slots.any { it.slot == f.call.slot && it.privacy == VoicePrivacy.PROTECTED }
            )
                continue
            if (
                (options.slot != 0 && (!f.call.slotKnown || options.slot != f.call.slot)) ||
                    (options.color >= 0 && options.color != f.call.color) ||
                    (options.target != 0L && options.target != f.call.destination)
            )
                continue
            if (f.sample < minAudioSample) continue
            val key = f.call.slot to f.call.callId
            val timeout = input.clock.sampleRate.toLong()
            if (
                options.slot == 0 &&
                    monitor != null &&
                    monitor != key &&
                    f.sample - monitorAt < timeout
            )
                continue
            if (monitor != key) {
                flushAudio()
                monitor = key
            }
            monitorDescription =
                if (!f.call.slotKnown) "Handheld · slot unknown"
                else
                    (if (f.call.inputKind == VoiceInputKind.DIRECT) "Direct · " else "") +
                        "Slot ${f.call.slot}"
            monitorKeyed = keyed(f)
            monitorAt = f.sample
            if (audio.size == AUDIO_CAPACITY) {
                audio.removeFirst()
                ++audioDrops
            }
            audio.addLast(Speech(f, runtime.now()))
        }
        status = "DMR · ${monitorDescription ?: "waiting for clear call"}"
    }

    private fun appendEvent(e: VoiceCallEvent): VoiceCallEvent {
        if (callEvents.size == EVENT_CAPACITY) {
            callEvents.removeFirst()
            ++eventDrops
        }
        val sequenced = e.copy(sequence = ++eventSequence)
        callEvents.addLast(sequenced)
        return sequenced
    }

    private fun publishData(
        batch: VoiceBatch,
        expected: VoiceSource?,
        through: Long,
        ticket: Long,
    ) {
        inputGeneration =
            dataOutput.publish(
                batch,
                expected,
                through,
                ticket,
                inputGeneration,
                sourceFirst,
                options.showUnverifiedFrames,
                reviewEpoch,
            )
    }

    /**
     * Independent single-consumer output for integration's Messages/Stations store, never recorder.
     */
    fun drainUnverifiedFrames(): List<VoiceUnverifiedFrame> =
        synchronized(lock) {
            checkPoolCurrency()
            dataOutput.drainReview()
        }

    fun deliverUnverified(
        event: VoiceUnverifiedFrame,
        accept: (VoiceUnverifiedFrame) -> Unit,
    ): Boolean =
        synchronized(lock) {
            checkPoolCurrency()
            if (
                closed ||
                    !enabled ||
                    !options.showUnverifiedFrames ||
                    event.reviewEpoch != reviewEpoch ||
                    event.revision != revision ||
                    event.source != source ||
                    event.nativeGeneration != dataOutput.dataGeneration ||
                    event.inputGeneration != inputGeneration
            )
                false
            else {
                accept(event)
                true
            }
        }

    fun drainDataEvents(): VoiceDataEventBatch =
        synchronized(lock) {
            checkPoolCurrency()
            dataOutput.drain(revision, source)
        }

    /** Recheck just before a short nonblocking store append, including after EOF; no IO/UI here. */
    fun deliverData(event: VoiceDataEvent, accept: (VoiceDataEvent) -> Unit): Boolean =
        synchronized(lock) {
            checkPoolCurrency()
            if (
                closed ||
                    !enabled ||
                    event.revision != revision ||
                    event.source != source ||
                    event.nativeGeneration != dataOutput.dataGeneration ||
                    event.inputGeneration != inputGeneration
            ) {
                dataOutput.reject(1)
                false
            } else {
                accept(event)
                true
            }
        }

    private fun publishEvent(
        e: VoiceCallEvent,
        expected: VoiceSource?,
        through: Long,
        ticket: Long,
    ) {
        val s = e.call.slot - 1
        if (
            e.source != expected ||
                e.call.revision != ticket ||
                s !in 0..1 ||
                e.call.activityId <= 0 ||
                e.sample < 0 ||
                (if (e.boundaryExclusive) e.sample > through else e.sample >= through) ||
                e.third !in 0..2 ||
                e.call.privacy == VoicePrivacy.UNKNOWN
        )
            return
        val prior = activeCalls[s]
        val same =
            prior?.call?.activityId == e.call.activityId && prior.call.revision == e.call.revision
        when (e.kind) {
            VoiceCallEventKind.START -> {
                if (same) return
                if (prior != null)
                    appendEvent(
                        prior.copy(
                            kind = VoiceCallEventKind.END,
                            reason = VoiceCallEventReason.REPLACED,
                            sample = e.sample,
                            third = e.third,
                        )
                    )
                activeCalls[s] = appendEvent(e)
            }
            VoiceCallEventKind.UPDATE ->
                if (same) {
                    activeCalls[s] = appendEvent(e)
                }
            VoiceCallEventKind.END ->
                if (same) {
                    activeCalls[s] = null
                    appendEvent(e)
                }
        }
    }

    private fun endCalls(reason: VoiceCallEventReason) {
        for (s in 0..1) activeCalls[s]?.let { e ->
            appendEvent(
                e.copy(
                    kind = VoiceCallEventKind.END,
                    reason = reason,
                    sample = maxOf(eventThrough, e.sample),
                    third = 0,
                    boundaryExclusive = true,
                )
            )
            activeCalls[s] = null
        }
    }

    /**
     * One integration-owned consumer; drain off acquisition/audio callbacks. Events survive
     * stop/key changes so already delivered STARTs receive a terminal boundary. On overrun,
     * lostEvents/sequence gaps and active make recovery explicit (never silent).
     */
    fun drainCallEvents(): VoiceCallEventBatch =
        synchronized(lock) {
            checkPoolCurrency()
            val result =
                VoiceCallEventBatch(callEvents.toList(), eventDrops, activeCalls.filterNotNull())
            callEvents.clear()
            result
        }

    /** Audio owner only. Drop wall-stale speech after route/output stalls. */
    fun pollAudio(): VoiceDelivery? =
        synchronized(lock) {
            checkPoolCurrency()
            while (audio.isNotEmpty() && runtime.now() - audio.first().at > 500_000_000L) {
                audio.removeFirst()
                ++audioDrops
            }
            if (audio.isEmpty()) null else VoiceDelivery(audioEpoch, audio.removeFirst().frame)
        }

    /** Short nonblocking native ring-write only; never open/close audio or wait here. */
    fun deliver(value: VoiceDelivery, write: (VoiceFrame) -> Unit): Boolean =
        synchronized(lock) {
            checkPoolCurrency()
            if (!enabled || value.epoch != audioEpoch || closed || !permitted(value.frame)) {
                ++stale
                false
            } else {
                write(value.frame)
                true
            }
        }

    fun isEnabled() = synchronized(lock) { enabled }

    private var providerGeneration = externalCodec?.generation

    fun control() =
        synchronized(lock) {
            checkPoolCurrency()
            if (providerGeneration != externalCodec?.generation) {
                providerGeneration = externalCodec?.generation
                flushAudio()
            }
            VoiceControl(enabled, audioEpoch, finished, failure)
        }

    fun hasAudio() = synchronized(lock) { audio.isNotEmpty() }

    fun snapshot() =
        synchronized(lock) {
            val showSignals =
                signalHistory.hasRecords && (finished || poolCurrent?.invoke() != false)
            VoiceSnapshot(
                enabled,
                revision,
                audioEpoch,
                status,
                options,
                slots.toList(),
                history.toList(),
                offered,
                accepted,
                overflow,
                stale,
                gaps,
                audioDrops,
                queue.size,
                highWater,
                wall,
                cpu,
                duration,
                finished,
                failure,
                diagnostics,
                source,
                next,
                addStats(retiredDiagnostics, diagnostics),
                retiredSegment,
                discardedIqBlocks,
                discardedIqComplex,
                keys.keyId,
                keys.channel,
                keys.status,
                cryptoStatus,
                eventDrops,
                dataOutput.snapshot(),
                if (showSignals) signalHistory.latest else null,
                if (showSignals) signalHistory.snapshot() else emptyList(),
            )
        }

    override fun close() =
        synchronized(lock) {
            closed = true
            keys.clear()
            options = options.copy(ignorePrivacyMute = false)
            resetLocked("Closed", VoiceCallEventReason.CLOSED)
        }
}
