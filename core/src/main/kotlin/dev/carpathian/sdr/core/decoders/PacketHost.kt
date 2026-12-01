package dev.carpathian.sdr.core.decoders

/**
 * Service-owned generic packet host. One bounded worker per plugin. Both input and final
 * publication check the host revision; cancelled drain results cannot reappear after a
 * retune/seek/disable. No joins, disk, maps or UI on offer().
 */
class PacketHost(private val decoder: PacketDecoder) {
    data class Snapshot(
        val enabled: Boolean = false,
        val source: String? = null,
        val status: String = "Off",
        val reports: List<PacketReport> = emptyList(),
        val dropped: Long = 0,
        val revision: Long = 0,
        val evicted: Long = 0,
        val iq: IqInputStats? = null,
    )

    private val lock = Any()
    private var revision = 0L
    private var source: String? = null
    private var enabled = false
    private var ended = false
    private var worker: PacketWorker? = null
    private var status = "Off"
    private var dropped = 0L
    private var lastClock: PacketClock? = null
    private var nextSample: Long? = null
    private val reports = ArrayDeque<PacketReport>()

    fun ticket(): Long = synchronized(lock) { revision }

    fun snapshot(): Snapshot =
        synchronized(lock) {
            Snapshot(enabled, source, status, reports.toList(), dropped, revision)
        }

    fun setEnabled(value: Boolean) =
        synchronized(lock) {
            if (enabled != value) {
                enabled = value
                invalidateLocked(if (value) "Waiting for compatible PCM" else "Off")
            }
        }

    fun beginSource(id: String) =
        synchronized(lock) {
            require(id.isNotBlank() && id.length <= 128)
            source = id
            ended = false
            invalidateLocked("Waiting for PCM")
        }

    fun invalidate(reason: String) = synchronized(lock) { invalidateLocked(reason) }

    fun gap(id: String, reason: String) =
        synchronized(lock) { if (source == id) invalidateLocked(reason) }

    private fun invalidateLocked(reason: String) {
        revision++
        worker?.close()
        worker = null
        lastClock = null
        nextSample = null
        status = if (enabled) reason.take(200) else "Off"
    }

    fun wants(id: String, ticket: Long) =
        synchronized(lock) { source == id && revision == ticket && enabled && !ended }

    fun offer(
        id: String,
        ticket: Long,
        pcm: FloatArray,
        count: Int,
        first: Long,
        rate: Int,
        center: Long? = null,
        offset: Long? = null,
    ): Boolean =
        synchronized(lock) {
            if (source != id || revision != ticket || !enabled || ended) return@synchronized false
            if (!decoder.accepts(rate)) {
                status = "Unsupported PCM rate: $rate Hz"
                return@synchronized false
            }
            try {
                var clock = PacketClock(id, "segment-$revision", rate, center, offset)
                if (lastClock != null && (lastClock != clock || nextSample != first)) {
                    invalidateLocked("Sample/source gap")
                    clock = PacketClock(id, "segment-$revision", rate, center, offset)
                }
                val w = worker ?: decoder.openWorker().also { worker = it }
                val accepted = w.offer(pcm, count, first, clock)
                if (accepted) {
                    lastClock = clock
                    nextSample = Math.addExact(first, count.toLong())
                    status = "Listening · $rate Hz PCM"
                } else {
                    dropped += w.droppedBlocks
                    invalidateLocked("Queue gap; reacquiring")
                }
                accepted
            } catch (e: Exception) {
                invalidateLocked("Decoder error: ${e.message}")
                false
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

    /** Off input thread; capture and final publication are separate transactions. */
    fun poll() {
        val binding = synchronized(lock) { worker?.let { it to revision } } ?: return
        val output = binding.first.drain()
        synchronized(lock) {
            if (worker !== binding.first || revision != binding.second) return
            // Per-worker drops are added once when overflow invalidates the binding.
            binding.first.failure?.let {
                invalidateLocked("Decoder error: $it")
                return
            }
            output.forEach { event ->
                when (event) {
                    is PacketOutput.Data -> {
                        reports.addLast(event.report)
                        while (reports.size > PACKET_HISTORY_LIMIT) reports.removeFirst()
                    }
                    is PacketOutput.Gap -> status = event.reason
                    PacketOutput.End -> status = "Complete"
                }
            }
        }
    }

    fun clear() =
        synchronized(lock) {
            reports.clear()
            dropped = 0
            invalidateLocked("History cleared")
        }
}
