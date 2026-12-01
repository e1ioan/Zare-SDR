package dev.carpathian.sdr.core.decoders.aprs

import dev.carpathian.sdr.core.decoders.ax25.*

/** Compatibility name for the common packet API v3 source clock. */
typealias PacketSource = dev.carpathian.sdr.core.decoders.PacketClock

sealed interface AprsEvent {
    data class Gap(val previous: PacketSource?, val next: PacketSource?, val reason: String) :
        AprsEvent

    data class Packet(
        val source: PacketSource,
        val observedFlagEndSample: Long,
        val frame: Ax25Frame,
        val report: AprsReport?,
    ) : AprsEvent {
        val receptionUtcMillis: Long?
            get() = source.utcMillis(observedFlagEndSample)
    }

    data class End(val source: PacketSource?, val nextSample: Long?) : AprsEvent
}

/**
 * Single-worker portable engine. A rejected input has NO state effect. Results are returned, never
 * delivered via user callbacks on the input path. Not wired to v2.
 */
class AprsEngine : AutoCloseable {
    private var source: PacketSource? = null
    private var next: Long? = null
    private var modem: Afsk1200? = null
    private var events: MutableList<AprsEvent>? = null
    private var closed = false

    fun process(
        pcm: FloatArray,
        count: Int,
        first: Long,
        metadata: PacketSource,
        discontinuity: String? = null,
    ): List<AprsEvent> {
        validate(pcm, count, first, metadata)
        check(!closed) { "Engine closed/EOF" }
        val output = ArrayList<AprsEvent>()
        if (source != metadata || next != first || discontinuity != null) {
            output.add(
                AprsEvent.Gap(
                    source,
                    metadata,
                    discontinuity?.take(200)
                        ?: if (source != metadata) "Source/segment changed" else "Sample gap/start",
                )
            )
            source = metadata
            modem =
                Afsk1200(metadata.sampleRate) { frame, tick ->
                    events!!.add(AprsEvent.Packet(metadata, tick, frame, AprsParser.parse(frame)))
                }
        }
        events = output
        try {
            modem!!.processValidated(pcm, count, first)
            next = first + count
        } finally {
            events = null
        }
        return output.toList()
    }

    /** Explicit gap must discard pending framing immediately, even with no further samples. */
    fun reset(reason: String): AprsEvent.Gap {
        check(!closed)
        val gap = AprsEvent.Gap(source, null, reason.take(200))
        source = null
        modem = null
        next = null
        return gap
    }

    /** No manufactured silence, sample advancement or partial packet publication. */
    fun finish(): AprsEvent.End {
        check(!closed)
        closed = true
        modem = null
        return AprsEvent.End(source, next)
    }

    override fun close() {
        closed = true
        modem = null
        events = null
    }

    companion object {
        const val MAX_BLOCK_SAMPLES = 8192

        fun validate(pcm: FloatArray, count: Int, first: Long, source: PacketSource) {
            require(count in 1..MAX_BLOCK_SAMPLES && count <= pcm.size)
            require(first >= 0 && first <= Long.MAX_VALUE - count)
            source.utcMillis(
                first + count
            ) // validate timestamp arithmetic BEFORE consuming any samples
            for (i in 0 until count) require(pcm[i].isFinite()) { "Nonfinite PCM" }
        }
    }
}

/**
 * Optional presentation-side bounded reducer, not a persistence layer. Generic AX.25 and
 * non-position APRS stay in the packet list. No inferred coordinates.
 */
class AprsStations(private val capacity: Int = 256) {
    init {
        require(capacity in 1..4096)
    }

    data class Station(
        val identity: String,
        val lastPacket: AprsEvent.Packet,
        val position: AprsReport.Position?,
        val lastPosition: AprsEvent.Packet?,
    )

    private val stations = LinkedHashMap<String, Station>()

    fun accept(packet: AprsEvent.Packet) {
        if (packet.report == null || packet.report is AprsReport.Unsupported) return
        // Source namespace isolates recordings/live receivers; segment gaps do not reset a station
        // identity.
        val id = "aprs:${packet.source.sourceId}:${packet.frame.source.text}"
        val old = stations[id]
        val sameSegment = old?.lastPacket?.source == packet.source
        if (sameSegment && old!!.lastPacket.observedFlagEndSample > packet.observedFlagEndSample)
            return
        val pos = packet.report as? AprsReport.Position
        val updated =
            Station(
                id,
                packet,
                pos ?: old?.position,
                if (pos != null) packet else old?.lastPosition,
            )
        stations.remove(id)
        stations[id] = updated
        while (stations.size > capacity) stations.remove(stations.keys.first())
    }

    fun snapshot(): List<Station> = stations.values.toList()

    fun clear() = stations.clear()
}
