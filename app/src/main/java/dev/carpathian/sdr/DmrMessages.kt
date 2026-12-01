package dev.carpathian.sdr

import dev.carpathian.sdr.core.decoders.ReceivedTarget
import dev.carpathian.sdr.core.decoders.voice.*

internal data class DmrStationKey(val radio: Long, val frequency: Long, val color: Int?)

internal data class DmrMessageSnapshot(
    val messages: List<VoiceDataEvent> = emptyList(),
    val stations: List<VoiceDataEvent> = emptyList(),
    val evicted: Long = 0,
    val locations: List<DmrPacketReport> = emptyList(),
    val targets: List<ReceivedTarget> = emptyList(),
)

/** Process-session history only. Called briefly within the host publication gate; no IO/flows. */
internal class DmrMessageStore {
    private val messages = ArrayDeque<VoiceDataEvent>()
    private val stations = LinkedHashMap<DmrStationKey, VoiceDataEvent>()
    private var evicted = 0L
    private var epoch = 0L
    private val namespace = java.util.UUID.randomUUID().toString()
    private val locations = ArrayDeque<DmrPacketReport>()
    private val targets = DmrTargetTable()

    @Synchronized fun epoch(): Long = epoch

    @Synchronized
    fun accept(event: VoiceDataEvent, expectedEpoch: Long) {
        if (epoch != expectedEpoch) return
        if (event.validation and 3 != 3) return
        if (event.location != null) {
            val report = DmrPacketReport(event, namespace)
            if (locations.size == 100) locations.removeFirst()
            locations.addLast(report)
            targets.accept(report)
        }
        if (event.text == null) return
        if (
            event.kind !in
                listOf(VoiceDataKind.MESSAGE, VoiceDataKind.PACKET, VoiceDataKind.LOCATION_REPORT)
        )
            return
        if (messages.size == 100) {
            messages.removeFirst()
            evicted++
        }
        messages.addLast(event)
        val key = DmrStationKey(event.radio ?: return, event.source.channelHz, event.color)
        stations.remove(key)
        stations[key] = event
        if (stations.size > 100) stations.remove(stations.keys.first())
    }

    @Synchronized
    fun snapshot() =
        DmrMessageSnapshot(
            messages.reversed(),
            stations.values.reversed(),
            evicted,
            locations.reversed(),
            targets.snapshot().reversed(),
        )

    @Synchronized
    fun clear() {
        epoch++
        messages.clear()
        stations.clear()
        evicted = 0
        locations.clear()
        targets.clear()
    }

    @Synchronized
    fun delete(sequence: Long) {
        messages.removeAll { it.sequence == sequence }
    }
}

internal fun dmrMessageFormat(e: VoiceDataEvent): String =
    when (e.format) {
        VoiceDataFormat.MOTOROLA_TMS -> "M-SMS"
        VoiceDataFormat.ETSI_UDP_TEXT -> "D-SMS"
        VoiceDataFormat.BAOFENG_H_SMS -> "H-SMS (experimental)"
        VoiceDataFormat.NMEA_RMC -> "GNSS / APRS"
        else -> "Received packet"
    }

internal fun dmrMessageMetadata(e: VoiceDataEvent): String =
    "${e.radio} → ${e.destination} · CC ${e.color ?: "?"} · " +
        (e.slot?.let { "Slot $it" } ?: "slot unknown") +
        if (e.duplicate) " · repeated datagram" else ""

internal fun dmrMessageDetails(e: VoiceDataEvent): String = buildString {
    appendLine(dmrMessageText(e))
    appendLine()
    appendLine(dmrMessageMetadata(e))
    appendLine(
        "${e.source.channelHz} Hz · ${dmrMessageFormat(e)} · ${e.protection.name.lowercase()}"
    )
    appendLine(
        "${if (e.group == true) "Group" else if (e.group == false) "Private" else "Unknown type"} · message #${e.sequence}"
    )
    appendLine("Source ${e.source.clock.sourceId} · segment ${e.source.clock.segmentId}")
    appendLine(
        "Observed IQ ${e.first.sample}+${e.first.third}/3 → ${e.last.sample}+${e.last.third}/3"
    )
    appendLine(
        "Reception source time: " +
            (e.source.clock.utcMillis(e.last.sample)?.let {
                java.time.Instant.ofEpochMilli(it).toString()
            } ?: "unknown")
    )
    append("Integrity: header / packet CRC verified")
    if (e.format in listOf(VoiceDataFormat.IPV4, VoiceDataFormat.MOTOROLA_TMS)) {
        append("; IPv4 checksum ")
        append(
            if (e.validation and VoiceDataEvent.IPV4_CHECKSUM != 0) "verified" else "not verified"
        )
        append("; UDP checksum ")
        append(
            if (e.validation and VoiceDataEvent.UDP_CHECKSUM != 0) "verified"
            else "not verified / absent"
        )
    }
    e.location?.let { append("; coordinates: ${it.latitude}, ${it.longitude}") }
    appendLine()
    append(
        "Transmitted time: " +
            (e.transmittedUtcMillis?.let { java.time.Instant.ofEpochMilli(it).toString() }
                ?: "unknown")
    )
}

/** Present control bytes explicitly, while the event/copy action retains the received text. */
internal fun dmrMessageText(e: VoiceDataEvent): String = buildString {
    for (c in e.text.orEmpty()) when {
        c == '\u0000' -> append("\\0")
        c.code < 32 && c !in listOf('\r', '\n', '\t') -> append("\\u%04x".format(c.code))
        else -> append(c)
    }
}
