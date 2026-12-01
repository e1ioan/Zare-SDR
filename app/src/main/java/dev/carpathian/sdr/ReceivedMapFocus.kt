package dev.carpathian.sdr

import dev.carpathian.sdr.core.decoders.*
import dev.carpathian.sdr.core.decoders.aprs.*

/**
 * An explicit map request owns its exact position even if later packets move the station or bounded
 * packet history evicts the selected report.
 */
data class ReceivedMapFocus(
    val id: String,
    val name: String,
    val position: ReceivedPosition,
    val request: Int = 0,
    val kind: ReceivedKind = ReceivedKind.STATION,
    val bearing: Double? = null,
)

internal fun packetMapFocus(packet: AprsEvent.Packet): ReceivedMapFocus? {
    val p = packet.report as? AprsReport.Position ?: return null
    return ReceivedMapFocus(
        "packet:${packet.source.sourceId}:${packet.source.segmentId}:${packet.observedFlagEndSample}:${packet.frame.source.text}",
        packet.frame.source.text,
        ReceivedPosition(p.latitude, p.longitude, packet.source, packet.observedFlagEndSample),
    )
}

internal fun stationMapFocus(target: ReceivedTarget): ReceivedMapFocus? =
    target.position?.let {
        ReceivedMapFocus(
            target.id,
            target.name,
            it,
            kind = target.kind,
            bearing = targetMapBearing(target),
        )
    }
