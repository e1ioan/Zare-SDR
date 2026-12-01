package dev.carpathian.sdr.core.decoders.aprs

import dev.carpathian.sdr.core.decoders.ax25.Ax25Frame

/** Initial APRS subset. Unknown/malformed APRS remains a validated raw AX.25 packet. */
sealed interface AprsReport {
    data class Position(
        val latitude: Double,
        val longitude: Double,
        val symbolTable: Char,
        val symbol: Char,
        val comment: String,
        val payloadTimestamp: String? = null,
    ) : AprsReport

    data class Status(val text: String, val payloadTimestamp: String? = null) : AprsReport

    data class Message(
        val addressee: String,
        val text: String,
        val messageId: String?,
        val kind: MessageKind = MessageKind.TEXT,
    ) : AprsReport

    data class Unsupported(val dataType: Int?) : AprsReport
}

enum class MessageKind {
    TEXT,
    ACK,
    REJECT,
}

object AprsParser {
    fun parse(frame: Ax25Frame): AprsReport? {
        if (!frame.isUi || frame.pid != 0xf0) return null
        return parseInformation(frame.copyInformation())
    }

    fun parseInformation(bytes: ByteArray): AprsReport {
        // Do not decode binary/high-bit data using replacement characters.
        if (bytes.isEmpty() || bytes.size > 256 || bytes.any { (it.toInt() and 255) !in 32..126 })
            return AprsReport.Unsupported(bytes.firstOrNull()?.toInt()?.and(255))
        val s = bytes.toString(Charsets.US_ASCII)
        return when (s[0]) {
            '!',
            '=' -> position(s, 1, null)
            '/',
            '@' -> {
                val t = s.getOrNull(7)
                if (
                    s.length < 8 ||
                        t !in listOf('z', '/', 'h') ||
                        !validTimestamp(s.substring(1, 7), t!!)
                )
                    unsupported(s)
                else position(s, 8, s.substring(1, 8))
            }
            '>' -> {
                // Status timestamps are DDHHMMz only (APRS101 ch.16).
                if (s.length >= 8 && s[7] == 'z' && s.substring(1, 7).all { it in '0'..'9' }) {
                    if (!validTimestamp(s.substring(1, 7), 'z') || s.length - 8 > 55) unsupported(s)
                    else AprsReport.Status(s.substring(8), s.substring(1, 8))
                } else if (s.length - 1 <= 62) AprsReport.Status(s.substring(1)) else unsupported(s)
            }
            ':' -> message(s)
            else -> unsupported(s)
        }
    }

    private fun unsupported(s: String) = AprsReport.Unsupported(s.firstOrNull()?.code)

    private fun validTimestamp(digits: String, suffix: Char): Boolean {
        if (!digits.all { it in '0'..'9' }) return false
        val a = digits.substring(0, 2).toInt()
        val b = digits.substring(2, 4).toInt()
        val c = digits.substring(4, 6).toInt()
        return if (suffix == 'h') a in 0..23 && b in 0..59 && c in 0..59
        else a in 1..31 && b in 0..23 && c in 0..59
    }

    private fun position(s: String, start: Int, timestamp: String?): AprsReport {
        if (s.length < start + 19) return unsupported(s)
        val lat = coordinate(s.substring(start, start + 8), true) ?: return unsupported(s)
        val lon = coordinate(s.substring(start + 9, start + 18), false) ?: return unsupported(s)
        val table = s[start + 8]
        val symbol = s[start + 18]
        if (table != '/' && table != '\\' && table !in '0'..'9' && table !in 'A'..'Z')
            return unsupported(s)
        // Ambiguous coordinates (spaces) are intentionally unsupported, never plotted as exact.
        return AprsReport.Position(lat, lon, table, symbol, s.substring(start + 19), timestamp)
    }

    private fun coordinate(s: String, latitude: Boolean): Double? {
        val degrees = if (latitude) 2 else 3
        if (s.length != degrees + 6 || s[degrees + 2] != '.') return null
        if (s.indices.any { it != degrees + 2 && it != s.lastIndex && s[it] !in '0'..'9' })
            return null
        val d = s.substring(0, degrees).toInt()
        val m = s.substring(degrees, s.lastIndex).toDoubleOrNull() ?: return null
        val max = if (latitude) 90 else 180
        if (d > max || m >= 60 || d == max && m != 0.0) return null
        val hemisphere = s.last()
        if (hemisphere !in if (latitude) "NS" else "EW") return null
        return (d + m / 60) * if (hemisphere == 'S' || hemisphere == 'W') -1 else 1
    }

    private fun message(s: String): AprsReport {
        if (s.length < 11 || s[10] != ':') return unsupported(s)
        val to = s.substring(1, 10).trimEnd()
        if (to.isEmpty()) return unsupported(s)
        val body = s.substring(11)
        if (body.length > 73) return unsupported(s)
        if (body.startsWith("ack") || body.startsWith("rej")) {
            val id = body.substring(3)
            if (id.length !in 1..5 || !id.all { it.isLetterOrDigit() }) return unsupported(s)
            return AprsReport.Message(
                to,
                body,
                id,
                if (body.startsWith("ack")) MessageKind.ACK else MessageKind.REJECT,
            )
        }
        if (body.any { it == '|' || it == '~' }) return unsupported(s)
        val at = body.indexOf('{')
        if (at < 0)
            return if (body.length <= 67) AprsReport.Message(to, body, null) else unsupported(s)
        val id = body.substring(at + 1)
        if (at > 67 || id.length !in 1..5 || !id.all { it.isLetterOrDigit() }) return unsupported(s)
        return AprsReport.Message(to, body.substring(0, at), id)
    }
}
