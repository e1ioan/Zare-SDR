package dev.carpathian.sdr.core.decoders.voice

import dev.carpathian.sdr.core.decoders.aprs.AprsParser
import dev.carpathian.sdr.core.decoders.aprs.AprsReport
import java.time.LocalDate

/** Interpret the radio's bytes only after the enclosing DMR packet has passed its CRC. */
object DmrReceivedCoordinates {
    private val number = "[+-]?[0-9]{1,3}\\.[0-9]+"
    private val pair = Regex("^\\s*($number)\\s*[,;]\\s*($number)\\s*$")
    private val geo = Regex("^geo:($number),($number)(?:[?;].*)?$", RegexOption.IGNORE_CASE)
    private val lat = Regex("\\b(?:lat|latitude)\\s*[:=]\\s*($number)", RegexOption.IGNORE_CASE)
    private val lon =
        Regex("\\b(?:lon|long|longitude)\\s*[:=]\\s*($number)", RegexOption.IGNORE_CASE)

    fun parse(text: String, validation: Int): VoiceLocation? {
        if (validation and 3 != 3 || text.length !in 1..VoiceDataEvent.MAX_TEXT_BYTES) return null
        return interpret(text)
    }

    data class UnverifiedPreview(val latitude: Double, val longitude: Double)

    fun previewUnverified(raw: ByteArray): UnverifiedPreview? {
        if (raw.size !in 1..1524) return null
        // Explicit user action only: bounded printable runs, including SMS UTF-16.
        // No inferred CRC bits, data event, key lookup or automatic map publication.
        val candidates = mutableListOf<String>()
        val ascii = raw.toString(Charsets.ISO_8859_1)
        candidates += ascii.trim('\u0000', '\r', '\n')
        candidates += Regex("[ -~]{7,}").findAll(ascii).map { it.value }
        for (little in listOf(true, false)) for (alignment in 0..1) {
            val run = StringBuilder()
            fun flush() {
                if (run.length >= 7) candidates += run.toString()
                run.setLength(0)
            }
            var index = alignment
            while (index + 1 < raw.size) {
                val low = raw[index + if (little) 0 else 1].toInt() and 255
                val high = raw[index + if (little) 1 else 0].toInt() and 255
                if (high == 0 && low in 32..126) run.append(low.toChar()) else flush()
                index += 2
            }
            flush()
        }
        val positions =
            candidates
                .flatMap { text ->
                    val start =
                        listOf(text.indexOf("$" + "GPRMC,"), text.indexOf("$" + "GNRMC,"))
                            .filter { it >= 0 }
                            .minOrNull()
                    val attempts =
                        listOfNotNull(
                            text,
                            start?.let {
                                text.substring(it).substringBefore('\r').substringBefore('\n')
                            },
                        )
                    attempts.mapNotNull { candidate ->
                        val p = interpret(candidate) ?: return@mapNotNull null
                        UnverifiedPreview(
                            p.latitude ?: return@mapNotNull null,
                            p.longitude ?: return@mapNotNull null,
                        )
                    }
                }
                .distinct()
        // Ambiguous raw content does not silently choose one coordinate pair.
        return positions.singleOrNull()
    }

    private fun interpret(text: String): VoiceLocation? {
        val trimmed = text.trimEnd('\u0000', '\r', '\n')
        if (trimmed.startsWith("\$GPRMC,") || trimmed.startsWith("\$GNRMC,")) return rmc(text)
        // A standard APRS information field or a TNC2 line; no inner AX.25 FCS is required here.
        val information =
            if (Regex("^[A-Za-z0-9-]+>[^:\\r\\n]+:").containsMatchIn(trimmed))
                trimmed.substringAfter(':')
            else trimmed
        val aprs = AprsParser.parseInformation(information.toByteArray(Charsets.UTF_8))
        if (aprs is AprsReport.Position)
            return VoiceLocation(
                VoiceFixValidity.VALID,
                aprs.latitude,
                aprs.longitude,
                nmeaChecksumValid = false,
                nmeaChecksumPresent = false,
                coordinateFormat = VoiceCoordinateFormat.APRS,
            )
        val match = geo.matchEntire(trimmed) ?: pair.matchEntire(trimmed)
        val latitude =
            match?.groupValues?.get(1)?.toDoubleOrNull()
                ?: lat.find(trimmed)?.groupValues?.get(1)?.toDoubleOrNull()
        val longitude =
            match?.groupValues?.get(2)?.toDoubleOrNull()
                ?: lon.find(trimmed)?.groupValues?.get(1)?.toDoubleOrNull()
        if (
            latitude == null ||
                longitude == null ||
                !latitude.isFinite() ||
                !longitude.isFinite() ||
                latitude !in -90.0..90.0 ||
                longitude !in -180.0..180.0
        )
            return null
        return VoiceLocation(
            VoiceFixValidity.VALID,
            latitude,
            longitude,
            nmeaChecksumValid = false,
            nmeaChecksumPresent = false,
            coordinateFormat = VoiceCoordinateFormat.DECIMAL,
        )
    }

    private fun rmc(original: String): VoiceLocation? =
        runCatching {
                val notes = mutableListOf<String>()
                val sentence = original.trimEnd('\u0000', '\r', '\n')
                if (!original.endsWith("\r\n")) notes += "Nonstandard NMEA termination"
                val star = sentence.indexOf('*')
                val body = if (star < 0) sentence.substring(1) else sentence.substring(1, star)
                val supplied =
                    if (star < 0) null
                    else
                        sentence
                            .substring(star + 1)
                            .takeIf { it.matches(Regex("[0-9A-Fa-f]{2}")) }
                            ?.toInt(16)
                val checksum = body.fold(0) { a, c -> a xor c.code }
                val checksumValid =
                    supplied != null && body.all { it.code in 32..126 } && checksum == supplied
                if (!checksumValid)
                    notes += if (star < 0) "NMEA checksum absent" else "NMEA checksum invalid"
                val f =
                    body.split(',').map { value ->
                        value.trimEnd('\u0000').also {
                            if (it != value) notes += "NUL-terminated NMEA field"
                        }
                    }
                require(f.size in 7..16 && f[0] in listOf("GPRMC", "GNRMC"))
                require(f[2] in listOf("A", "V"))
                val invalidFix = f[2] == "V" || f.getOrNull(12) == "N"
                fun coordinate(value: String, hemisphere: String, latitude: Boolean): Double {
                    require(value.matches(Regex("[0-9]{3,5}(?:\\.[0-9]+)?")))
                    val whole = value.substringBefore('.')
                    val width = if (latitude) 4 else 5
                    require(whole.length <= width)
                    if (whole.length != width) notes += "Coordinate leading zero omitted"
                    val degrees = whole.dropLast(2).toInt()
                    val minutes = value.drop(whole.length - 2).toDouble()
                    val max = if (latitude) 90 else 180
                    require(
                        degrees <= max &&
                            minutes.isFinite() &&
                            minutes < 60 &&
                            (degrees < max || minutes == 0.0)
                    )
                    require(hemisphere in if (latitude) listOf("N", "S") else listOf("E", "W"))
                    return (degrees + minutes / 60) * if (hemisphere in listOf("S", "W")) -1 else 1
                }
                val latitude = if (invalidFix) null else coordinate(f[3], f[4], true)
                val longitude = if (invalidFix) null else coordinate(f[5], f[6], false)
                // Malformed optional fields do not invalidate independently interpretable
                // coordinates.
                fun decimal(index: Int): Double? =
                    f.getOrNull(index)
                        ?.takeIf { it.matches(Regex("[0-9]+(?:\\.[0-9]+)?")) }
                        ?.toDoubleOrNull()
                        ?.takeIf { it.isFinite() }
                val speed = decimal(7)?.times(1852.0 / 3600.0)?.takeIf { it.isFinite() }
                val course = decimal(8)?.takeIf { it in 0.0..<360.0 }
                val time =
                    runCatching {
                            val t = f[1]
                            val d = f[9]
                            require(
                                t.matches(Regex("[0-9]{6}(?:\\.[0-9]{1,9})?")) &&
                                    d.matches(Regex("[0-9]{6}"))
                            )
                            val h = t.take(2).toInt()
                            val m = t.substring(2, 4).toInt()
                            val s = t.substring(4, 6).toInt()
                            require(h in 0..23 && m in 0..59 && s in 0..59)
                            val day = d.take(2).toInt()
                            val month = d.substring(2, 4).toInt()
                            val year = d.takeLast(2).toInt()
                            LocalDate.of(
                                2000 + year,
                                month,
                                day,
                            ) // Calendar check only; never invent a transmitted century.
                            VoiceGnssTime(
                                year,
                                month,
                                day,
                                h,
                                m,
                                s,
                                t.substringAfter('.', "").padEnd(9, '0').toInt(),
                            )
                        }
                        .getOrNull()
                VoiceLocation(
                    if (invalidFix) VoiceFixValidity.INVALID else VoiceFixValidity.VALID,
                    latitude,
                    longitude,
                    speed,
                    course,
                    reportedTime = time,
                    nmeaChecksumValid = checksumValid,
                    nmeaChecksumPresent = star >= 0,
                    formatNotes = notes.distinct(),
                )
            }
            .getOrNull()
}
