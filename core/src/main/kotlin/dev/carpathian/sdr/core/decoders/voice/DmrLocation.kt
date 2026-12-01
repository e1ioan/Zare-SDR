package dev.carpathian.sdr.core.decoders.voice

import java.time.LocalDate

enum class VoiceCoordinateFormat {
    NMEA_RMC,
    APRS,
    DECIMAL,
}

enum class VoiceFixValidity {
    VALID,
    INVALID,
}

/** RMC has only a two-digit year. Retain it, without inventing a century or UTC epoch. */
data class VoiceGnssTime(
    val yearTwoDigits: Int,
    val month: Int,
    val day: Int,
    val hour: Int,
    val minute: Int,
    val second: Int,
    val nanos: Int,
)

/** Degrees, metres/second, degrees true. RMC supplies neither altitude nor accuracy. */
data class VoiceLocation(
    val fixValidity: VoiceFixValidity,
    val latitude: Double?,
    val longitude: Double?,
    val speedMetresPerSecond: Double? = null,
    val courseDegrees: Double? = null,
    val altitudeMetres: Double? = null,
    val accuracyMetres: Double? = null,
    val reportedTime: VoiceGnssTime? = null,
    val reportedUtcMillis: Long? = null,
    val nmeaChecksumValid: Boolean = true,
    val nmeaChecksumPresent: Boolean = true,
    val coordinateFormat: VoiceCoordinateFormat = VoiceCoordinateFormat.NMEA_RMC,
    val formatNotes: List<String> = emptyList(),
) {
    init {
        require((latitude != null) == (longitude != null))
        require((fixValidity == VoiceFixValidity.VALID) == (latitude != null))
        require(latitude == null || latitude.isFinite() && latitude in -90.0..90.0)
        require(longitude == null || longitude.isFinite() && longitude in -180.0..180.0)
        require(
            speedMetresPerSecond == null ||
                speedMetresPerSecond.isFinite() && speedMetresPerSecond >= 0
        )
        require(
            courseDegrees == null ||
                courseDegrees.isFinite() && courseDegrees >= 0 && courseDegrees < 360
        )
        require(altitudeMetres == null || altitudeMetres.isFinite())
        require(accuracyMetres == null || accuracyMetres.isFinite() && accuracyMetres >= 0)
    }
}

/** Exact qualified ASCII GPRMC envelope; not arbitrary SMS, LRRP, LIP or AX.25. */
object DmrNmeaRmc {
    private val decimal = Regex("[0-9]+(?:\\.[0-9]+)?")

    /** Only call for an already framed DMR location candidate with header/packet CRC status. */
    fun parsePacket(sentence: String, validation: Int): VoiceLocation? {
        if (validation != 3 && validation != 19) return null
        val location = parse(sentence, allowInvalidChecksum = true) ?: return null
        return location.takeIf { it.nmeaChecksumValid == (validation and 16 != 0) }
    }

    fun parse(sentence: String, allowInvalidChecksum: Boolean = false): VoiceLocation? =
        runCatching {
                require(
                    sentence.length in 12..82 &&
                        sentence.startsWith("\$GPRMC,") &&
                        sentence.endsWith("\r\n")
                )
                val star = sentence.length - 5
                require(
                    sentence[star] == '*' &&
                        sentence.substring(star + 1, star + 3).matches(Regex("[0-9A-F]{2}"))
                )
                var checksum = 0
                for (c in sentence.substring(1, star)) {
                    require(c.code in 32..126 && c != '$' && c != '*')
                    checksum = checksum xor c.code
                }
                val checksumValid = checksum == sentence.substring(star + 1, star + 3).toInt(16)
                require(checksumValid || allowInvalidChecksum)
                val f = sentence.substring(1, star).split(',')
                require(f.size == 13 && f[0] == "GPRMC" && f[2] in listOf("A", "V"))
                // Only observed autonomous/differential valid fixes; estimated/manual/simulated not
                // accepted.
                require(f[12] in listOf("A", "D", "N"))
                require(
                    f[10].isEmpty() && f[11].isEmpty()
                ) // magnetic variation profile not qualified
                val time =
                    if (f[1].isEmpty() && f[9].isEmpty()) null
                    else {
                        require(
                            f[1].matches(Regex("[0-9]{6}(?:\\.[0-9]{1,9})?")) &&
                                f[9].matches(Regex("[0-9]{6}"))
                        )
                        val h = f[1].substring(0, 2).toInt()
                        val m = f[1].substring(2, 4).toInt()
                        val s = f[1].substring(4, 6).toInt()
                        require(h in 0..23 && m in 0..59 && s in 0..59)
                        val day = f[9].substring(0, 2).toInt()
                        val month = f[9].substring(2, 4).toInt()
                        val y = f[9].substring(4, 6).toInt()
                        LocalDate.of(
                            2000 + y,
                            month,
                            day,
                        ) // calendar validation only, not a transmitted century
                        VoiceGnssTime(
                            y,
                            month,
                            day,
                            h,
                            m,
                            s,
                            f[1].substringAfter('.', "").padEnd(9, '0').toInt(),
                        )
                    }
                if (f[2] == "V" || f[12] == "N") {
                    VoiceLocation(
                        VoiceFixValidity.INVALID,
                        null,
                        null,
                        reportedTime = time,
                        nmeaChecksumValid = checksumValid,
                    )
                } else {
                    fun coordinate(v: String, hemisphere: String, digits: Int, limit: Int): Double {
                        require(v.matches(Regex("[0-9]{${digits+2}}(?:\\.[0-9]+)?")))
                        require(
                            hemisphere in if (digits == 2) listOf("N", "S") else listOf("E", "W")
                        )
                        val deg = v.take(digits).toInt()
                        val min = v.drop(digits).toDouble()
                        require(min < 60 && deg <= limit && (deg < limit || min == 0.0))
                        return (deg + min / 60) *
                            if (hemisphere == "S" || hemisphere == "W") -1 else 1
                    }
                    fun optional(v: String): Double? =
                        if (v.isEmpty()) null
                        else {
                            require(decimal.matches(v))
                            v.toDouble().also { require(it.isFinite()) }
                        }
                    VoiceLocation(
                        VoiceFixValidity.VALID,
                        coordinate(f[3], f[4], 2, 90),
                        coordinate(f[5], f[6], 3, 180),
                        optional(f[7])?.times(1852.0 / 3600.0),
                        optional(f[8]),
                        reportedTime = time,
                        nmeaChecksumValid = checksumValid,
                    )
                }
            }
            .getOrNull()
}
