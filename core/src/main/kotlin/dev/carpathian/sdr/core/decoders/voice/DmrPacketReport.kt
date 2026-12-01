package dev.carpathian.sdr.core.decoders.voice

import dev.carpathian.sdr.core.decoders.*

/** namespace must be unique to a reception/replay owner lifetime; never just a radio ID. */
data class DmrPacketReport(
    val event: VoiceDataEvent,
    val namespace: String,
    val stationName: String? = null,
) : PacketReport {
    init {
        require(namespace.isNotBlank() && namespace.length <= 128)
        require(stationName == null || stationName.length <= 128)
        require(event.location != null && event.validation and 3 == 3)
    }

    override val protocol = "dmr"
    override val source: ReceivedClock
        get() = event.source.clock

    // Floor only for the existing map model. Exact first/last sample+third remain in event.
    override val observedSample: Long
        get() = event.last.sample

    val position: ReceivedPosition?
        get() =
            event.location
                ?.takeIf { it.fixValidity == VoiceFixValidity.VALID }
                ?.let {
                    ReceivedPosition(
                        requireNotNull(it.latitude),
                        requireNotNull(it.longitude),
                        source,
                        observedSample,
                    )
                }

    val identity: String
        get() {
            val parts =
                listOf(
                    namespace,
                    source.sourceId,
                    source.segmentId,
                    event.source.channelHz,
                    event.color,
                    event.slot,
                    event.radio,
                    event.revision,
                    event.nativeGeneration,
                    event.inputGeneration,
                )
            return "dmr:" +
                parts.joinToString("") {
                    val s = it.toString()
                    "${s.length}:$s"
                }
        }
}

/** Single-owner bounded station state. Only new valid positions change position age/trails. */
class DmrTargetTable(private val capacity: Int = 256, private val trailCapacity: Int = 64) {
    init {
        require(capacity in 1..256 && trailCapacity in 1..64)
    }

    private val targets = linkedMapOf<String, ReceivedTarget>()
    private val revisions = linkedMapOf<String, Long>()

    fun accept(report: DmrPacketReport): Boolean {
        val e = report.event
        val revision = revisions[report.namespace]
        if (revision != null && e.revision < revision) return false
        revisions[report.namespace] = e.revision
        while (revisions.size > capacity) revisions.remove(revisions.keys.first())
        if (e.duplicate) return false
        val point = report.position ?: return false
        val old = targets[report.identity]
        val previous = (old?.lastReport as? DmrPacketReport)?.event
        if (previous != null && e.last <= previous.last) return false
        val trail =
            old?.trail
                .orEmpty()
                .takeIf {
                    it.lastOrNull()?.let { p ->
                        p.source == point.source &&
                            kotlin.math.abs(p.longitude - point.longitude) <= 180
                    } != false
                }
                .orEmpty()
        targets.remove(report.identity)
        targets[report.identity] =
            ReceivedTarget(
                report.identity,
                "dmr",
                report.stationName?.takeIf { it.isNotBlank() } ?: "DMR ${e.radio}",
                report,
                point,
                (trail + point).takeLast(trailCapacity),
                ReceivedKind.STATION,
            )
        while (targets.size > capacity) targets.remove(targets.keys.first())
        return true
    }

    fun snapshot(): List<ReceivedTarget> = targets.values.toList()

    fun clear() {
        targets.clear()
        revisions.clear()
    }

    /** A caller-observed gap cannot connect subsequent reports to a prior trail. */
    fun gap() {
        targets.replaceAll { _, target -> target.copy(trail = emptyList()) }
    }
}
