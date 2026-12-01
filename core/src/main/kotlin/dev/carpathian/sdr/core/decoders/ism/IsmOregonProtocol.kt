package dev.carpathian.sdr.core.decoders.ism

/** Nibble-aligned decoded Oregon payload. Ignore unsupported sensor IDs. */
internal object IsmOregonProtocol {
    fun decode(w: IsmBits, version: Int): IsmReading? {
        if (w.bitCount < 56) return null
        val type = w.bits(0, 16)
        val model: String
        val checksum: Int
        when {
            version == 2 && type == 0x1d20 -> {
                model = if (w.bitCount >= 76) "Oregon-THGR122N" else "Oregon-THGR228N"
                checksum = 15
            }
            version == 2 && type == 0x1d30 -> {
                model = "Oregon-THGR968"
                checksum = 15
            }
            version == 2 && type == 0xec40 -> {
                model = if (w.bitCount >= 76) "Oregon-THR228N" else "Oregon-THN132N"
                checksum = 12
            }
            version == 2 && type == 0xcc43 -> {
                model = "Oregon-THN129"
                checksum = 12
            }
            version == 2 && type == 0xcc23 -> {
                model = "Oregon-THGR328N"
                checksum = 15
            }
            version == 2 && type == 0x2d10 -> {
                model = "Oregon-RGR968"
                checksum = 16
            }
            version == 2 && type == 0x3d00 -> {
                model = "Oregon-WGR968"
                checksum = 17
            }
            version == 2 && type == 0x5d50 -> {
                model = "Oregon-BTHR918"
                checksum = 19
            }
            version == 2 && type == 0x5d60 -> {
                model = "Oregon-BHTR968"
                checksum = 19
            }
            version == 3 && (type and 0xf0ff == 0xf024 || type == 0xf8b4) -> {
                model = "Oregon-THGR810"
                checksum = 15
            }
            version == 3 && type == 0xc844 -> {
                model = "Oregon-THN802"
                checksum = 12
            }
            version == 3 && type in listOf(0x2914, 0x2d14) -> {
                model = if (type == 0x2914) "Oregon-PCR800" else "Oregon-PCR800a"
                checksum = 18
            }
            version == 3 && type in listOf(0x1984, 0x1994) -> {
                model = "Oregon-WGR800"
                checksum = 17
            }
            else -> return null
        }
        val length = (checksum + 2) * 4
        if (w.bitCount < length) return null
        fun n(i: Int) = w.bits(i * 4, 4)
        if ((0 until checksum).sumOf(::n) and 255 != n(checksum) + 16 * n(checksum + 1)) return null
        val bytes =
            ByteArray((length + 7) / 8) { i ->
                (w.bits(i * 8, minOf(8, length - i * 8)) shl maxOf(0, 8 - (length - i * 8)))
                    .toByte()
            }
        val canonical = IsmBits(bytes, length)
        val r =
            IsmReading(
                IsmFamily.OREGON,
                model,
                n(5) + 16 * n(6),
                n(4),
                null,
                null,
                n(7) and 4 == 0,
                null,
                IsmIntegrity.CHECKSUM,
                1,
                if (version == 2) w else canonical,
            )
        fun bcd(vararg p: Int): Boolean = p.all { n(it) <= 9 }
        return when (model) {
            "Oregon-RGR968" -> {
                if (!bcd(8, 9, 10, 11, 12, 13, 14, 15)) return null
                r.copy(
                    rainRateMmPerHour = (n(9) * 100 + n(8) * 10 + n(10)) / 10.0,
                    rainTotalMm =
                        (n(15) * 10000 + n(14) * 1000 + n(13) * 100 + n(12) * 10 + n(11)) / 10.0,
                )
            }
            "Oregon-PCR800",
            "Oregon-PCR800a" -> {
                if (!(8..17).all { n(it) <= 9 }) return null
                r.copy(
                    rainRateMmPerHour =
                        (n(11) * 1000 + n(10) * 100 + n(9) * 10 + n(8)) / 100.0 * 25.4,
                    rainTotalMm =
                        (n(17) * 100 +
                            n(16) * 10 +
                            n(15) +
                            n(14) / 10.0 +
                            n(13) / 100.0 +
                            n(12) / 1000.0) * 25.4,
                )
            }
            "Oregon-WGR800" -> {
                if (!bcd(11, 12, 13, 14, 15, 16)) return null
                val gust = n(11) / 10.0 + n(12) + 10 * n(13)
                val avg = n(14) / 10.0 + n(15) + 10 * n(16)
                if (gust > 56 || avg > 56) return null
                r.copy(windAverageMps = avg, windGustMps = gust, windDirectionDegrees = n(8) * 22.5)
            }
            "Oregon-WGR968" -> {
                if (!(8..16).all { n(it) <= 9 }) return null
                val dir = n(10) * 100 + n(9) * 10 + n(8)
                if (dir >= 360) return null
                r.copy(
                    windDirectionDegrees = dir.toDouble(),
                    windGustMps = n(11) / 10.0 + n(12) + n(13) / 10.0,
                    windAverageMps = n(14) / 10.0 + n(15) + n(16) / 10.0,
                )
            }
            else -> {
                val th = checksum != 12
                if (!bcd(8, 9, 10) || n(11) and 7 != 0 || th && !bcd(12, 13)) return null
                val t = (n(10) * 100 + n(9) * 10 + n(8)) / 10.0 * if (n(11) and 8 != 0) -1 else 1
                if (t !in -60.0..80.0) return null
                r.copy(
                    temperatureCelsius = t,
                    humidityPercent = if (th) n(13) * 10 + n(12) else null,
                    pressureHpa =
                        when (model) {
                            "Oregon-BTHR918" -> (n(15) + 16 * n(16) + 795).toDouble()
                            "Oregon-BHTR968" -> (n(15) + 16 * n(16) + 856).toDouble()
                            else -> null
                        },
                )
            }
        }
    }
}
