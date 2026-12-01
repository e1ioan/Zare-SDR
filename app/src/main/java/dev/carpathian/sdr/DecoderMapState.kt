package dev.carpathian.sdr

import androidx.compose.runtime.saveable.listSaver
import dev.carpathian.sdr.core.decoders.*
import dev.carpathian.sdr.core.decoders.ais.aisEntityKind

internal fun saveDecoderFocus(f: ReceivedMapFocus): List<Any> =
    with(f.position) {
        listOf(
            f.id,
            f.name,
            f.request,
            latitude,
            longitude,
            sample,
            source is IqClock,
            source.sourceId,
            source.segmentId,
            source.sampleRate,
            source.hardwareCenterHz ?: 0L,
            source.channelOffsetHz ?: 0L,
            source.sampleZeroUtcMillis ?: 0L,
            source.hardwareCenterHz != null,
            source.channelOffsetHz != null,
            source.sampleZeroUtcMillis != null,
            f.kind.name,
            f.bearing ?: -1.0,
        )
    }

internal fun restoreDecoderFocus(v: List<Any>): ReceivedMapFocus {
    val center = (v[10] as Long).takeIf { v[13] as Boolean }
    val offset = (v[11] as Long).takeIf { v[14] as Boolean }
    val utc = (v[12] as Long).takeIf { v[15] as Boolean }
    val clock =
        if (v[6] as Boolean)
            IqClock(v[7] as String, v[8] as String, v[9] as Int, requireNotNull(center), utc)
        else PacketClock(v[7] as String, v[8] as String, v[9] as Int, center, offset, utc)
    val id = v[0] as String
    val name = v[1] as String
    val kind =
        ReceivedKind.entries.firstOrNull { it.name == v.getOrNull(16) }
            ?: when (id.substringBefore(':')) {
                "adsb" -> ReceivedKind.AIRCRAFT
                "horus",
                "rs41" -> ReceivedKind.SONDE
                "ais",
                "message" ->
                    (id.substringAfterLast(':').takeIf { id.startsWith("ais:") } ?: name)
                        .toIntOrNull()
                        ?.let { aisEntityKind(it).receivedKind() } ?: ReceivedKind.VESSEL
                else -> ReceivedKind.STATION
            }
    return ReceivedMapFocus(
        id,
        name,
        ReceivedPosition(v[3] as Double, v[4] as Double, clock, v[5] as Long),
        v[2] as Int,
        kind,
        (v.getOrNull(17) as? Double)?.takeIf { it in 0.0..360.0 },
    )
}

internal val DecoderFocusSaver =
    listSaver<ReceivedMapFocus?, Any>(
        save = { focus -> focus?.let { saveDecoderFocus(it) } ?: emptyList() },
        restore = { values -> if (values.isEmpty()) null else restoreDecoderFocus(values) },
    )
