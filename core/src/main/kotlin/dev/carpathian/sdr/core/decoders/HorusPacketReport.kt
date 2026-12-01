package dev.carpathian.sdr.core.decoders

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** CRC-verified standard fields only. Unknown payload IDs and custom bytes remain uninterpreted. */
class HorusPacketReport
private constructor(
    override val source: IqClock,
    override val observedSample: Long,
    val receivedAtMillis: Long,
    private val wire: ByteArray,
    val version: Int,
    val payloadId: Int,
    val sequence: Int,
    val payloadTime: String?,
    val latitude: Double?,
    val longitude: Double?,
    val altitudeMetres: Int,
    val speedKmh: Int,
    val satellites: Int,
    val temperatureC: Int,
    val batteryVolts: Double,
) : PacketReport {
    override val protocol = "horus"

    fun copyPayload() = wire.copyOf()

    companion object {
        fun parse(
            source: IqClock,
            sample: Long,
            received: Long,
            bytes: ByteArray,
        ): HorusPacketReport? {
            if (bytes.size != 22 && bytes.size != 32) return null
            var crc = 0xffff
            for (i in 0 until bytes.size - 2) {
                crc = crc xor ((bytes[i].toInt() and 255) shl 8)
                repeat(8) {
                    crc = ((crc shl 1) xor (if (crc and 0x8000 != 0) 0x1021 else 0)) and 65535
                }
            }
            fun u(i: Int) = bytes[i].toInt() and 255
            if (crc != u(bytes.size - 2) + (u(bytes.size - 1) shl 8)) return null
            val v2 = bytes.size == 32
            val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            val id = if (v2) b.short.toInt() and 65535 else b.get().toInt() and 255
            val sequence = b.short.toInt() and 65535
            val h = b.get().toInt() and 255
            val m = b.get().toInt() and 255
            val s = b.get().toInt() and 255
            val time =
                if (h < 24 && m < 60 && s < 60)
                    "%02d:%02d:%02d".format(java.util.Locale.ROOT, h, m, s)
                else null
            val lat = b.float.toDouble()
            val lon = b.float.toDouble()
            val altitude = b.short.toInt() and 65535
            val speed = b.get().toInt() and 255
            val sats = b.get().toInt() and 255
            val temp = b.get().toInt()
            val battery = (b.get().toInt() and 255) * 5.0 / 255
            val valid =
                sats >= 4 &&
                    lat.isFinite() &&
                    lon.isFinite() &&
                    lat in -90.0..90.0 &&
                    lon in -180.0..180.0 &&
                    !(lat == 0.0 && lon == 0.0)
            return HorusPacketReport(
                source,
                sample,
                received,
                bytes.copyOf(),
                if (v2) 2 else 1,
                id,
                sequence,
                time,
                lat.takeIf { valid },
                lon.takeIf { valid },
                altitude,
                speed,
                sats,
                temp,
                battery,
            )
        }
    }
}

class HorusPoolPlugin : IqPacketDecoder {
    override val id = "horus-iq"

    override fun accepts(rate: Int, center: Long) = false

    override fun openWorker(): IqPacketWorker = error("Horus requires the normalized IQ pool")
}
