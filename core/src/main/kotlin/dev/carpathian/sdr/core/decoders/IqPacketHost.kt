package dev.carpathian.sdr.core.decoders

/**
 * Publication rechecks worker identity AND revision, even when overflow recovery reuses the same
 * worker. Never joins or processes IQ on the acquisition thread.
 */
class IqPacketHost(
    private val decoder: IqPacketDecoder,
    private val publicationLock: Any = Any(),
    private val onAccepted: (Long, PacketOutput) -> Unit = { _, _ -> },
) {
    private val lock = Any()
    private var revision = 0L
    private var source: String? = null
    private var enabled = false
    private var ended = false
    private var worker: IqPacketWorker? = null
    private var status = "Off"
    private var dropped = 0L
    private var evicted = 0L
    private var publishedEvictions = 0L
    private var lastClock: IqClock? = null
    private var nextSample: Long? = null
    private var lastArrival: Long? = null
    private var stats = IqInputStats(limit = decoder.maxComplexSamples)
    private val reports = ArrayDeque<PacketReport>()

    fun ticket(): Long = synchronized(lock) { revision }

    fun snapshot(): PacketHost.Snapshot =
        synchronized(lock) {
            PacketHost.Snapshot(
                enabled,
                source,
                status,
                reports.toList(),
                dropped,
                revision,
                evicted + (worker?.evictedEvents ?: 0),
                stats.copy(worker = decoder.telemetry?.snapshot()),
            )
        }

    fun setEnabled(value: Boolean) =
        synchronized(lock) {
            if (enabled != value) {
                enabled = value
                invalidateLocked(if (value) "Waiting for compatible IQ" else "Off")
            }
        }

    private fun resetCounters() {
        stats = IqInputStats(limit = decoder.maxComplexSamples)
        dropped = 0
        evicted = 0
        lastArrival = null
        decoder.telemetry?.reset()
    }

    fun beginSource(id: String) =
        synchronized(lock) {
            require(id.isNotBlank() && id.length <= 128)
            source = id
            ended = false
            invalidateLocked("Waiting for compatible IQ")
            resetCounters()
        }

    fun invalidate(reason: String) = synchronized(lock) { invalidateLocked(reason) }

    fun gap(id: String, reason: String) =
        synchronized(lock) { if (source == id) invalidateLocked(reason) }

    private fun invalidateLocked(reason: String) {
        evicted += worker?.evictedEvents ?: 0
        publishedEvictions = 0
        revision++
        worker?.close()
        worker = null
        lastClock = null
        nextSample = null
        stats = stats.copy(controlResets = stats.controlResets + 1, lastReset = reason.take(200))
        status = if (enabled) reason.take(200) else "Off"
    }

    fun wants(id: String, ticket: Long) =
        synchronized(lock) { source == id && revision == ticket && enabled && !ended }

    fun offer(
        id: String,
        ticket: Long,
        iq: ByteArray,
        count: Int,
        first: Long,
        rate: Int,
        center: Long,
    ): Boolean {
        val called = System.nanoTime()
        return synchronized(lock) {
            val acquired = System.nanoTime()
            if (!enabled || ended) return@synchronized false
            if (source != id || revision != ticket) {
                stats = stats.copy(staleOffers = stats.staleOffers + 1)
                return@synchronized false
            }
            val now = called
            val interval = lastArrival?.let { now - it }
            lastArrival = now
            stats =
                stats.copy(
                    offeredBlocks = stats.offeredBlocks + 1,
                    offeredSamples = stats.offeredSamples + count.coerceAtLeast(0),
                    lockWaitNanos = stats.lockWaitNanos + (acquired - called),
                    maxLockWaitNanos = maxOf(stats.maxLockWaitNanos, acquired - called),
                    minBlock =
                        if (stats.offeredBlocks == 0L) count else minOf(stats.minBlock, count),
                    maxBlock = maxOf(stats.maxBlock, count),
                    minArrivalNanos =
                        interval?.let { minOf(stats.minArrivalNanos ?: it, it) }
                            ?: stats.minArrivalNanos,
                    maxArrivalNanos = maxOf(stats.maxArrivalNanos, interval ?: 0),
                )
            try {
                fun reject(reason: String): Boolean {
                    stats =
                        stats.copy(
                            rejectedInput = stats.rejectedInput + 1,
                            lastReject = reason.take(200),
                        )
                    status = "Rejected IQ: ${reason.take(160)}"
                    return false
                }
                if (count !in 1..decoder.maxComplexSamples || count > iq.size / 2 || first < 0)
                    return@synchronized reject(
                        "count=$count complex, bytes=${iq.size}, limit=${decoder.maxComplexSamples}, first=$first"
                    )
                val stop =
                    try {
                        Math.addExact(first, count.toLong())
                    } catch (_: ArithmeticException) {
                        return@synchronized reject("Complex index overflow")
                    }
                if (!decoder.accepts(rate, center)) {
                    if (worker != null) invalidateLocked("Incompatible IQ")
                    stats =
                        stats.copy(
                            incompatible = stats.incompatible + 1,
                            lastReject = "rate=$rate center=$center",
                        )
                    status = "${decoder.id}: incompatible IQ rate/center"
                    return@synchronized false
                }
                var clock =
                    try {
                        IqClock(id, "segment-$revision", rate, center)
                    } catch (e: IllegalArgumentException) {
                        return@synchronized reject(e.message ?: "clock")
                    }
                if (lastClock != null && (lastClock != clock || nextSample != first)) {
                    stats =
                        stats.copy(
                            sourceGaps = stats.sourceGaps + 1,
                            missingSamples =
                                stats.missingSamples +
                                    (first - (nextSample ?: first)).coerceAtLeast(0),
                            gapExpected = nextSample,
                            gapActual = first,
                        )
                    invalidateLocked("Sample/source gap")
                    clock = IqClock(id, "segment-$revision", rate, center)
                }
                val w =
                    try {
                        worker
                            ?: decoder.openWorker().also {
                                worker = it
                                stats = stats.copy(workerStarts = stats.workerStarts + 1)
                            }
                    } catch (e: Exception) {
                        stats = stats.copy(workerFailures = stats.workerFailures + 1)
                        invalidateLocked("Worker open failed: ${e.message}")
                        return@synchronized false
                    }
                val before = w.droppedBlocks
                val accepted =
                    try {
                        w.offer(iq, count, first, clock)
                    } catch (e: IllegalArgumentException) {
                        return@synchronized reject(e.message ?: "worker input")
                    } catch (e: ArithmeticException) {
                        return@synchronized reject(e.message ?: "worker clock")
                    } catch (e: Exception) {
                        stats = stats.copy(workerFailures = stats.workerFailures + 1)
                        invalidateLocked("Worker offer failed: ${e.message}")
                        return@synchronized false
                    }
                if (accepted) {
                    lastClock = clock
                    nextSample = stop
                    stats =
                        stats.copy(
                            acceptedBlocks = stats.acceptedBlocks + 1,
                            firstSample = stats.firstSample ?: first,
                            nextSample = stop,
                        )
                    status =
                        "Listening · ${decoder.id.removeSuffix("-iq").uppercase()} · $rate complex/s"
                } else if (w.droppedBlocks > before) {
                    val lost = w.droppedBlocks - before
                    dropped += lost
                    stats = stats.copy(queueOverflows = stats.queueOverflows + lost)
                    if (w.overflowRecoverySupported && w.failure == null) {
                        // Worker already invalidated its generation and recycled queued
                        // input. Retire publication revision, NOT its thread/pool/engine.
                        revision++
                        lastClock = null
                        nextSample = null
                        publishedEvictions = w.evictedEvents
                        stats =
                            stats.copy(
                                recoveryResets = stats.recoveryResets + 1,
                                lastReset = "Queue overflow; worker reused",
                            )
                        status = "IQ queue overflow; reacquiring on existing worker"
                    } else invalidateLocked("IQ queue overflow; reacquiring")
                } else {
                    stats =
                        if (w.failure != null) stats.copy(workerFailures = stats.workerFailures + 1)
                        else stats.copy(workerRefusals = stats.workerRefusals + 1)
                    invalidateLocked(
                        w.failure?.let { "Worker failed: $it" }
                            ?: "Worker refused input (closed/finishing)"
                    )
                }
                accepted
            } finally {
                val elapsed = System.nanoTime() - called
                stats =
                    stats.copy(
                        offerNanos = stats.offerNanos + elapsed,
                        maxOfferNanos = maxOf(stats.maxOfferNanos, elapsed),
                    )
            }
        }
    }

    fun endSource(id: String, natural: Boolean) =
        synchronized(lock) {
            if (source != id) return@synchronized
            ended = true
            if (natural && worker != null) {
                worker?.finish()
                status = if (enabled) "Finishing" else "Off"
            } else {
                invalidateLocked("Stopped")
                source = null
            }
        }

    fun poll() {
        val binding = synchronized(lock) { worker?.let { it to revision } } ?: return
        val output = binding.first.drain()
        publish(output) {
            if (worker !== binding.first || revision != binding.second) return@publish false
            binding.first.failure?.let {
                stats = stats.copy(workerFailures = stats.workerFailures + 1)
                invalidateLocked("Decoder error: $it")
                return@publish false
            }
            val lost = binding.first.evictedEvents
            if (lost != publishedEvictions) {
                acceptLocked(PacketOutput.Gap("Output mailbox eviction"))
                publishedEvictions = lost
            }
            true
        }
    }

    fun publishExternal(
        id: String,
        ticket: Long,
        output: List<PacketOutput>,
        current: () -> Boolean,
    ): Boolean = publish(output) {
        enabled && !ended && source == id && revision == ticket && worker == null && current()
    }

    // Both producers enter in coordinator -> host order. The gate and sink run
    // in the same transaction as history so retune/stop cannot split publication.
    private fun publish(output: List<PacketOutput>, validLocked: () -> Boolean): Boolean =
        synchronized(publicationLock) {
            synchronized(lock) {
                if (!validLocked()) return false
                output.forEach(::acceptLocked)
                true
            }
        }

    private fun acceptLocked(event: PacketOutput) {
        recordLocked(event)
        if (event == PacketOutput.End) ended = true
        onAccepted(revision, event)
    }

    private fun recordLocked(event: PacketOutput) {
        when (event) {
            is PacketOutput.Data -> {
                reports.addLast(event.report)
                while (reports.size > PACKET_HISTORY_LIMIT) reports.removeFirst()
            }
            is PacketOutput.Gap -> status = event.reason
            PacketOutput.End -> status = "Complete"
        }
    }

    fun clear() =
        synchronized(lock) {
            reports.clear()
            invalidateLocked("History cleared")
            resetCounters()
        }
}
