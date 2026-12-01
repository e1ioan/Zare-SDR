package dev.carpathian.sdr

import org.json.JSONObject

internal data class SsdvLiveSnapshot(
    val jpeg: ByteArray,
    val metadata: JSONObject,
    val label: String,
    val complete: Boolean,
)

internal object LiveImageWindowPolicy {
    fun detected(previous: DecoderWindow) =
        if (previous == DecoderWindow.MAXIMIZED) previous else DecoderWindow.WINDOW
}

internal fun ssdvHeader(name: String, m: LongArray): String {
    val progress =
        if (m[10] == 2L) "100% · Complete"
        else if (m[17] > 0) "~${(m[16] * 100 / m[17]).coerceIn(0,99)}%" else "progress unknown"
    return "$name · image ${m[1]} · ${m[4]} received / ${m[5]} observed gaps · $progress"
}

internal fun ssdvMetadata(name: String, m: LongArray, transport: String, length: Int) =
    JSONObject()
        .put("callsign", name)
        .put("imageId", m[1])
        .put("transport", transport)
        .put("packetLength", length)
        .put("uniquePackets", m[4])
        .put("observedGaps", m[5])
        .put("totalPackets", if (m[6] < 0) JSONObject.NULL else m[6])
        .put("duplicates", m[7])
        .put("correctedPackets", m[8])
        .put("correctedSymbols", m[9])
        .put("width", m[2])
        .put("height", m[3])
        .put("highestMcu", m[16])
        .put("totalMcus", m[17])
        .put(
            "disposition",
            when (m[10]) {
                2L -> "COMPLETE"
                3L -> "EXPIRED"
                4L -> "CONFLICT"
                else -> "PARTIAL"
            },
        )
        .put("sourceFirstSample", m[12])
        .put("sourceLastSample", m[13])
        .put("receivedAt", m[14])
