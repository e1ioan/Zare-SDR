package dev.carpathian.sdr

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Called only for CRC16-verified Wenet payloads; payload time never becomes receive time. */
internal object WenetTelemetry {
    fun text(bytes: ByteArray): String? {
        if (bytes.size != 256) return null
        val type = bytes[0].toInt() and 255
        return when (type) {
            0 -> {
                val n = bytes[1].toInt() and 255
                if (n > 252) return null
                val payload = bytes.copyOfRange(4, 4 + n)
                if (payload.any { (it.toInt() and 255) > 127 }) return null
                "Text #${((bytes[2].toInt() and 255) shl 8) or (bytes[3].toInt() and 255)}: ${payload.toString(Charsets.US_ASCII).replace(Regex("[\\p{Cntrl}&&[^\\n]]"), " ")}"
            }
            1 -> {
                val b = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
                val week = b.getShort(1).toInt() and 65535
                val tow = b.getInt(3).toLong() and 0xffffffffL
                val lat = b.getFloat(8)
                val lon = b.getFloat(12)
                val alt = b.getFloat(16)
                val fix = bytes[33].toInt() and 255
                if (
                    fix !in 2..3 ||
                        !lat.isFinite() ||
                        !lon.isFinite() ||
                        !alt.isFinite() ||
                        lat !in -90f..90f ||
                        lon !in -180f..180f ||
                        tow >= 604800000
                )
                    "GNSS · no valid fix"
                else
                    "GNSS $lat, $lon · ${if(fix == 3) "$alt m" else "altitude unknown (2D fix)"} · GPS week $week / ${tow / 1000.0} s"
            }
            else -> null
        }
    }
}
