package dev.carpathian.sdr.core.decoders.rs41

import kotlin.math.*

data class Rs41Position(
    val latitude: Double,
    val longitude: Double,
    val ellipsoidAltitudeMetres: Double,
    val horizontalMetresPerSecond: Double,
    val trackDegrees: Double?,
    val verticalMetresPerSecond: Double,
    val satellites: Int,
)

/** GPS week/time is payload time. Not UTC; no hard-coded leap-second guess. */
data class Rs41GpsTime(val week: Int, val timeOfWeekMillis: Long)

class Rs41Block(val type: Int, val crcValid: Boolean, private val data: ByteArray) {
    fun copyPayload() = data.copyOf()
}

class Rs41Frame
internal constructor(
    private val raw: ByteArray,
    private val repaired: ByteArray,
    val correctedPositions: List<Int>,
    val headerCorrectedBits: Int,
    val serial: String,
    val frameNumber: Int,
    val batteryVolts: Double?,
    val gpsTime: Rs41GpsTime?,
    val position: Rs41Position?,
    val calibrationIndex: Int?,
    private val calibration: ByteArray?,
    val blocks: List<Rs41Block>,
) {
    fun copyReceivedBytes() = raw.copyOf()

    fun copyCorrectedBytes() = repaired.copyOf()

    fun copyCalibrationBytes() = calibration?.copyOf()

    val extended
        get() = raw.size == 518
}

object Rs41Protocol {
    // Protocol constants from pinned rs1729/RS rs41.txt, not runtime GPL code.
    private val header =
        byteArrayOf(
            0x86.toByte(),
            0x35,
            0xf4.toByte(),
            0x40,
            0x93.toByte(),
            0xdf.toByte(),
            0x1a,
            0x60,
        )
    private val mask =
        "96833e51b14908983205590ef944c6262160c2ea795d6da15469470cdce85cf1f776827f0799a22c937c3063f5102e61d0bcb4b606aaf423786e3baebf7b4cc1"
            .chunked(2)
            .map { it.toInt(16) }

    fun whiten(bytes: ByteArray) =
        ByteArray(bytes.size) { (bytes[it].toInt() xor mask[it % 64]).toByte() }

    fun crc(bytes: ByteArray): Int {
        var r = 65535
        for (b in bytes) {
            r = r xor ((b.toInt() and 255) shl 8)
            repeat(8) {
                r = if (r and 0x8000 != 0) (r shl 1) xor 0x1021 else r shl 1
                r = r and 65535
            }
        }
        return r
    }

    fun decode(received: ByteArray): Rs41Frame? {
        require(received.size == 320 || received.size == 518)
        val headerErrors =
            (0..7).sumOf { Integer.bitCount((received[it].toInt() xor header[it].toInt()) and 255) }
        if (headerErrors > 3) return null
        val fec = Rs41Fec.decode(received) ?: return null
        val b = fec.bytes
        header.copyInto(b)
        if ((b[56].toInt() and 255) != (if (b.size == 320) 15 else 240)) return null
        val blocks = ArrayList<Rs41Block>()
        var at = 57
        while (at < b.size) {
            if (at + 4 > b.size) return null
            val type = b[at].toInt() and 255
            val n = b[at + 1].toInt() and 255
            if (at + 4 + n > b.size) return null
            val p = b.copyOfRange(at + 2, at + 2 + n)
            blocks.add(Rs41Block(type, crc(p) == u16(b, at + 2 + n), p))
            at += n + 4
        }
        // Ambiguous duplicate core blocks are not trusted.
        fun good(type: Int, n: Int): ByteArray? {
            val candidates = blocks.filter { it.type == type }
            if (candidates.size != 1) return null
            return candidates
                .single()
                .takeIf { it.crcValid }
                ?.copyPayload()
                ?.takeIf { it.size == n }
        }
        val identity = good(0x79, 40) ?: return null
        val serial = identity.copyOfRange(2, 10).map { it.toInt() and 255 }
        if (serial.any { it !in 48..57 && it !in 65..90 }) return null
        val time =
            good(0x7c, 30)?.let { p ->
                val week = u16(p, 0)
                val tow = u32(p, 2)
                if (week > 0 && tow < 604800000) Rs41GpsTime(week, tow) else null
            }
        val position = good(0x7b, 21)?.let(::position)
        val cal = identity[23].toInt() and 255
        val batt = (identity[10].toInt() and 255) / 10.0
        return Rs41Frame(
            received.copyOf(),
            b,
            fec.correctedPositions,
            headerErrors,
            serial.map { it.toChar() }.joinToString(""),
            u16(identity, 0),
            batt.takeIf { it > 0 && it <= 30 },
            time,
            position,
            cal.takeIf { it <= 50 },
            if (cal <= 50) identity.copyOfRange(24, 40) else null,
            blocks.toList(),
        )
    }

    private fun u16(b: ByteArray, p: Int) =
        (b[p].toInt() and 255) or ((b[p + 1].toInt() and 255) shl 8)

    private fun u32(b: ByteArray, p: Int): Long {
        var x = 0L
        for (i in 0..3) x = x or ((b[p + i].toLong() and 255) shl (8 * i))
        return x
    }

    private fun position(b: ByteArray): Rs41Position? {
        val sats = b[18].toInt() and 255
        if (sats !in 4..64) return null
        val x = u32(b, 0).toInt() / 100.0
        val y = u32(b, 4).toInt() / 100.0
        val z = u32(b, 8).toInt() / 100.0
        val p = hypot(x, y)
        val r = hypot(p, z)
        if (r !in 6_300_000.0..6_500_000.0) return null
        val a = 6378137.0
        val f = 1.0 / 298.257223563
        val e = f * (2 - f)
        val lon = atan2(y, x)
        var lat = atan2(z, p * (1 - e))
        var alt = 0.0
        repeat(8) {
            val n = a / sqrt(1 - e * sin(lat).pow(2))
            alt = if (p < 1e-6) abs(z) - a * (1 - f) else p / cos(lat) - n
            lat = atan2(z, p * (1 - e * n / (n + alt)))
        }
        if (!alt.isFinite() || alt !in -1000.0..80000.0 || !lat.isFinite()) return null
        val vx = u16(b, 12).toShort() / 100.0
        val vy = u16(b, 14).toShort() / 100.0
        val vz = u16(b, 16).toShort() / 100.0
        val north = -vx * sin(lat) * cos(lon) - vy * sin(lat) * sin(lon) + vz * cos(lat)
        val east = -vx * sin(lon) + vy * cos(lon)
        val up = vx * cos(lat) * cos(lon) + vy * cos(lat) * sin(lon) + vz * sin(lat)
        val speed = hypot(north, east)
        if (speed > 350 || abs(up) > 350) return null
        return Rs41Position(
            Math.toDegrees(lat),
            Math.toDegrees(lon),
            alt,
            speed,
            if (speed < .01) null else (Math.toDegrees(atan2(east, north)) + 360) % 360,
            up,
            sats,
        )
    }
}
