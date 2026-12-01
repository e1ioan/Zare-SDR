package dev.carpathian.sdr.core.decoders

import dev.carpathian.sdr.core.decoders.aprs.AprsParser
import dev.carpathian.sdr.core.decoders.aprs.AprsReport

/** Preserves spaces inside and at the end of all fixed-width RF fields. */
data class DstarHeader(
    val flags: List<Int>,
    val rpt2: String,
    val rpt1: String,
    val your: String,
    val my: String,
    val suffix: String,
) {
    companion object {
        fun fromVerified(bytes: ByteArray): DstarHeader {
            require(bytes.size == 41)
            fun field(start: Int, size: Int) = String(bytes, start, size, Charsets.US_ASCII)
            return DstarHeader(
                (0..2).map { bytes[it].toInt() and 255 },
                field(3, 8),
                field(11, 8),
                field(19, 8),
                field(27, 8),
                field(35, 4),
            )
        }
    }
}

data class DstarFix(
    val latitude: Double,
    val longitude: Double,
    val kind: String,
    val gpsTime: String? = null,
    val speedKnots: Double? = null,
    val course: Double? = null,
    val altitudeMeters: Double? = null,
)

data class DstarPositionReport(
    override val source: IqClock,
    override val observedSample: Long,
    val fraction96000: Int,
    val callsign: String,
    val fix: DstarFix,
) : PacketReport {
    override val protocol = "dstar"
}

object DstarGps {
    private val time = Regex("(?:[01][0-9]|2[0-3])[0-5][0-9](?:[0-5][0-9]|60)(?:\\.[0-9]+)?")
    private val decimal = Regex("[+-]?[0-9]+(?:\\.[0-9]+)?")

    private fun number(s: String?) =
        s?.takeIf { decimal.matches(it) }?.toDoubleOrNull()?.takeIf { it.isFinite() }

    private fun coordinate(s: String, h: String, lat: Boolean): Double? {
        val deg = if (lat) 2 else 3
        if (
            !s.matches(
                if (lat) Regex("[0-9]{4}(?:\\.[0-9]+)?") else Regex("[0-9]{5}(?:\\.[0-9]+)?")
            )
        )
            return null
        val hemi = if (lat) listOf("N", "S") else listOf("E", "W")
        if (h !in hemi) return null
        val minutes = number(s.substring(deg)) ?: return null
        val v = s.take(deg).toInt() + minutes / 60
        if (minutes >= 60 || v > (if (lat) 90 else 180)) return null
        return if (h == hemi.first()) v else -v
    }

    // line includes the on-air terminating CR. GPS-A covers this byte in its CRC.
    fun parse(line: String, my: String): DstarFix? {
        if (line.length !in 6..384 || !line.endsWith('\r') || my.isBlank()) return null
        if (line.startsWith("\$\$CRC")) {
            if (
                line.length < 13 ||
                    line[9] != ',' ||
                    !line.substring(5, 9).matches(Regex("[a-fA-F0-9]{4}"))
            )
                return null
            val packet = line.substring(10)
            var crc = 65535
            for (c in packet) {
                crc = crc xor c.code
                repeat(8) { crc = (crc ushr 1) xor (if (crc and 1 != 0) 0x8408 else 0) }
            }
            if ((crc xor 65535) != line.substring(5, 9).toInt(16)) return null
            val header = packet.substringBefore(':')
            val source = header.substringBefore('>')
            if (
                !header.contains('>') ||
                    !header
                        .substringAfter('>')
                        .matches(Regex("[A-Za-z0-9/-]+(?:,[A-Za-z0-9/*-]+)*")) ||
                    !source.matches(Regex("[A-Z0-9]{1,8}(?:-[A-Z0-9]{1,2})?")) ||
                    source.substringBefore('-') !=
                        my.trim().substringBefore(' ').substringBefore('-')
            )
                return null
            val pos =
                AprsParser.parseInformation(
                    packet.dropLast(1).substringAfter(':', "").toByteArray(Charsets.US_ASCII)
                ) as? AprsReport.Position ?: return null
            val c = Regex("^([0-9]{3})/([0-9]{3})").find(pos.comment)
            val feet =
                Regex("/A=([0-9]{6})(?![0-9])").find(pos.comment)?.groupValues?.get(1)?.toDouble()
            return DstarFix(
                pos.latitude,
                pos.longitude,
                "GPS-A",
                pos.payloadTimestamp,
                c?.groupValues?.get(2)?.toDouble(),
                c?.groupValues?.get(1)?.toDouble()?.takeIf { it in 1.0..360.0 },
                feet?.times(.3048),
            )
        }
        val s = line.dropLast(1)
        val star = s.lastIndexOf('*')
        if (
            !s.startsWith('$') ||
                star < 2 ||
                star != s.length - 3 ||
                !s.takeLast(2).matches(Regex("[a-fA-F0-9]{2}"))
        )
            return null
        if (s.substring(1, star).fold(0) { a, c -> a xor c.code } != s.takeLast(2).toInt(16))
            return null
        val f = s.substring(1, star).split(',')
        if (!f[0].matches(Regex("[A-Z]{2}(GGA|RMC)")) || !time.matches(f.getOrNull(1).orEmpty()))
            return null
        val rmc = f[0].endsWith("RMC")
        if (rmc) {
            if (f.size < 10 || f[2] != "A" || f.getOrNull(12) in setOf("N", "V")) return null
        } else if (f.size < 11 || (f[6].toIntOrNull() ?: 0) !in 1..5) return null
        val i = if (rmc) 3 else 2
        val lat = coordinate(f[i], f[i + 1], true) ?: return null
        val lon = coordinate(f[i + 2], f[i + 3], false) ?: return null
        val date =
            if (rmc)
                f[9].takeIf {
                    it.matches(Regex("[0-9]{6}")) &&
                        runCatching {
                                java.time.LocalDate.of(
                                    2000 + it.takeLast(2).toInt(),
                                    it.substring(2, 4).toInt(),
                                    it.take(2).toInt(),
                                )
                            }
                            .isSuccess
                }
            else null
        if (rmc && date == null) return null
        return DstarFix(
            lat,
            lon,
            if (rmc) "RMC" else "GGA",
            listOfNotNull(date, f[1]).joinToString(" "),
            if (rmc) number(f[7])?.takeIf { it >= 0 } else null,
            if (rmc) number(f[8])?.takeIf { it in 0.0..360.0 } else null,
            if (!rmc && f[10] == "M") number(f[9]) else null,
        )
    }
}

/** Receives only positively framed, already descrambled chunks from one attributed call. */
class DstarSlowData {
    private var expected = 1
    private var half: ByteArray? = null
    private val text = StringBuilder()
    private var nextText = 0
    private var lastText: String? = null
    private val line = StringBuilder()
    private var lineStart = -1L
    private var sequence = 0L

    fun reset() {
        cycle()
        line.clear()
        lastText = null
        sequence = 0
        lineStart = -1
    }

    private fun cycle() {
        half = null
        expected = 1
        text.clear()
        nextText = 0
    }

    fun discard() {
        cycle()
        line.clear()
        lineStart = -1
    }

    fun accept(
        slot: Int,
        chunk: ByteArray,
        identity: String,
        onText: (String) -> Unit,
        onFix: (DstarFix) -> Unit,
    ) {
        sequence++
        if (line.isNotEmpty() && sequence - lineStart > 250) {
            line.clear()
            lineStart = -1
        }
        if (slot == 0) {
            if (expected != 21) discard()
            cycle()
            return
        }
        if (slot !in 1..20 || chunk.size != 3) {
            discard()
            return
        }
        if (slot != expected) {
            discard()
            expected = slot + 1
            return
        }
        expected++
        if (slot % 2 == 1) {
            half = chunk.copyOf()
            return
        }
        val left = half ?: return
        half = null
        val raw = left + chunk
        val type = raw[0].toInt() and 255
        if (type in 0x40..0x43) {
            val index = type and 3
            if (index == 0) {
                nextText = 0
                text.clear()
            }
            if (index != nextText || raw.drop(1).any { it.toInt() !in 32..126 }) {
                text.clear()
                nextText = 0
                return
            }
            text.append(String(raw, 1, 5, Charsets.US_ASCII))
            nextText++
            if (nextText == 4) {
                val msg = text.toString().trimEnd()
                if (msg.isNotBlank() && msg != lastText) {
                    onText(msg)
                    lastText = msg
                }
            }
        } else if (type ushr 4 == 3) {
            val len = type and 15
            if (len !in 1..5) {
                line.clear()
                return
            }
            for (j in 1..len) {
                val c = (raw[j].toInt() and 255).toChar()
                if (c == '\r') {
                    if (line.isNotEmpty())
                        DstarGps.parse(line.toString() + "\r", identity)?.let(onFix)
                    line.clear()
                } else if (c.code !in 32..126 || line.length >= 383) {
                    line.clear()
                } else if (line.isNotEmpty() || c == '$') {
                    if (line.isEmpty()) lineStart = sequence
                    line.append(c)
                }
            }
        }
    }
}
