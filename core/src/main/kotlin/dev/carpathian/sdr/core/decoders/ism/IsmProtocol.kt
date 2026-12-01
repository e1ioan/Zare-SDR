package dev.carpathian.sdr.core.decoders.ism

/** Protocol membership is deliberately finite. This is NOT all of rtl_433. */
enum class IsmFamily {
    NEXUS,
    RUBICSON,
    FINE_OFFSET,
    BRESSER_3CH,
    AURIOL_VAUNO,
    PROLOGUE,
    TFA_TWIN_PLUS,
    AURIOL_HG02832,
    AURIOL_AFW2A1,
    AURIOL_AFT77B2,
    GT_WT02,
    GT_WT03,
    LACROSSE_TX141,
    ACURITE_606,
    ACURITE_TOWER,
    ACURITE_986,
    OREGON,
    WH1080,
    WH1050,
    BRESSER_FSK,
    ECOWITT_WH51,
}

enum class IsmIntegrity {
    CRC8,
    CHECKSUM,
    REPEATED_NO_CHECKSUM,
}

class IsmBits(bytes: ByteArray, val bitCount: Int) {
    private val wire: ByteArray

    init {
        require(bitCount in 1..512 && bytes.size == (bitCount + 7) / 8)
        require(
            bitCount % 8 == 0 || (bytes.last().toInt() and ((1 shl (8 - bitCount % 8)) - 1)) == 0
        )
        wire = bytes.copyOf()
    }

    fun copyBytes() = wire.copyOf()

    fun bits(start: Int, length: Int): Int {
        require(start >= 0 && length in 0..24 && start <= bitCount - length)
        var v = 0
        for (i in start until start + length) v =
            (v shl 1) or ((wire[i / 8].toInt() ushr (7 - i % 8)) and 1)
        return v
    }

    val hex
        get() = wire.joinToString("") { "%02X".format(it.toInt() and 255) }
}

data class IsmReading(
    val family: IsmFamily,
    val model: String,
    val deviceId: Int,
    val channel: Int?,
    val temperatureCelsius: Double?,
    val humidityPercent: Int?,
    val batteryOk: Boolean?,
    val testButton: Boolean?,
    val integrity: IsmIntegrity,
    val repetitions: Int,
    val bits: IsmBits,
    val windAverageMps: Double? = null,
    val windGustMps: Double? = null,
    val windDirectionDegrees: Double? = null,
    val rainTotalMm: Double? = null,
    val rainRateMmPerHour: Double? = null,
    val pressureHpa: Double? = null,
    val soilMoisturePercent: Int? = null,
    val batteryVolts: Double? = null,
    val channelCenterHz: Long? = null,
    val sensorType: Int? = null,
) {
    val displayId: String
        get() = ismDisplayId(model, deviceId)

    val receptionKey: String
        get() = (channelCenterHz?.toString() ?: "OOK") + ":" + bits.hex
}

internal fun ismDisplayId(model: String, id: Int): String =
    if (model == "Bresser-6in1" || model == "Fineoffset-WH51") id.toUInt().toString(16).uppercase()
    else id.toString()

/**
 * Original protocol parser; field/timing definitions from pinned rtl_433. CRC wins the
 * Rubicson/Nexus ambiguity. No-CRC Nexus always requires repeats and reports weaker integrity; a
 * repeat is not authentication.
 */
object IsmProtocol {
    fun crc8(bytes: ByteArray, initial: Int = 0): Int {
        require(initial in 0..255)
        var c = initial
        for (b in bytes) {
            c = c xor (b.toInt() and 255)
            repeat(8) {
                c = if (c and 128 != 0) (c shl 1) xor 0x31 else c shl 1
                c = c and 255
            }
        }
        return c
    }

    fun decode(family: IsmFamily, rows: List<IsmBits>): List<IsmReading> {
        require(rows.size <= 32)
        if (rows.isEmpty()) return emptyList()
        // Eight leading sync bits are characteristic of Alecto V1, which
        // otherwise overlaps the checksum-less Prologue layout.
        if (family == IsmFamily.PROLOGUE && rows.first().bitCount <= 8) return emptyList()
        val out = ArrayList<IsmReading>()
        val groups =
            rows.groupBy { w ->
                val meaningful =
                    when (family) {
                        IsmFamily.NEXUS,
                        IsmFamily.RUBICSON -> minOf(36, w.bitCount)
                        IsmFamily.BRESSER_3CH -> minOf(40, w.bitCount)
                        else -> w.bitCount
                    }
                val b =
                    ByteArray((meaningful + 7) / 8) { i ->
                        (w.bits(i * 8, minOf(8, meaningful - i * 8)) shl
                                maxOf(0, 8 - (meaningful - i * 8)))
                            .toByte()
                    }
                meaningful.toString() + ":" + IsmBits(b, meaningful).hex
            }
        for (g in groups.values) {
            val b = g.first()
            val n = g.size
            val r =
                when (family) {
                    IsmFamily.NEXUS,
                    IsmFamily.RUBICSON -> ppm(b, n, family)
                    IsmFamily.FINE_OFFSET -> fine(b, n)
                    IsmFamily.BRESSER_3CH -> bresser(b, n)
                    IsmFamily.AURIOL_VAUNO -> auriolVauno(b, n)
                    IsmFamily.OREGON ->
                        (IsmOregonProtocol.decode(b, 2) ?: IsmOregonProtocol.decode(b, 3))?.copy(
                            repetitions = n
                        )
                    else -> IsmWeatherProtocols.decode(family, b, n, rows.size)
                }
            if (r != null) out.add(r)
        }
        return out.toList()
    }

    private fun ppm(w: IsmBits, n: Int, family: IsmFamily): IsmReading? {
        if (
            w.bitCount !in (if (family == IsmFamily.NEXUS) 36..37 else 36..38) ||
                n < 3 ||
                w.bits(24, 4) != 15
        )
            return null
        val bytes = w.copyBytes()
        val crc =
            byteArrayOf(
                bytes[0],
                bytes[1],
                bytes[2],
                (bytes[3].toInt() and 240).toByte(),
                w.bits(28, 8).toByte(),
            )
        val validCrc = crc8(crc, 0x6c) == 0
        if ((family == IsmFamily.RUBICSON) != validCrc) return null
        val channel = w.bits(10, 2) + 1
        if (family == IsmFamily.NEXUS && channel > 3) return null
        val raw = w.bits(12, 12)
        val temperature = (if (raw and 2048 != 0) raw - 4096 else raw) / 10.0
        if (temperature !in -60.0..80.0) return null
        val h = w.bits(28, 8)
        if (family == IsmFamily.NEXUS && h > 100) return null
        val model =
            if (family == IsmFamily.RUBICSON) "Rubicson-Temperature"
            else if (h == 0) "Nexus-T" else "Nexus-TH"
        return IsmReading(
            family,
            model,
            w.bits(0, 8),
            channel,
            temperature,
            if (family == IsmFamily.RUBICSON || h == 0) null else h,
            w.bits(8, 1) != 0,
            if (family == IsmFamily.NEXUS) w.bits(9, 1) != 0 else null,
            if (validCrc) IsmIntegrity.CRC8 else IsmIntegrity.REPEATED_NO_CHECKSUM,
            n,
            w,
        )
    }

    private fun fine(w: IsmBits, n: Int): IsmReading? {
        val pre =
            when (w.bitCount) {
                48 -> 8
                47,
                55 -> 7
                49 -> 9
                else -> return null
            }
        if (w.bits(0, pre) != (1 shl pre) - 1) return null
        val b = ByteArray((w.bitCount - pre) / 8) { w.bits(pre + 8 * it, 8).toByte() }
        if (
            b.size !in 5..6 ||
                crc8(b.copyOfRange(0, 4)) != (b[4].toInt() and 255) ||
                (b[0].toInt() ushr 4 and 15) != 4
        )
            return null
        val humidity = b[3].toInt() and 255
        if (humidity > 100 && humidity != 255) return null
        val tfa = w.bitCount == 55 && humidity == 255
        if (
            w.bitCount == 55 &&
                ((b.take(5).sumOf { it.toInt() and 255 }) and 255) != (b[5].toInt() and 255)
        )
            return null
        val raw = ((b[1].toInt() and 15) shl 8) or (b[2].toInt() and 255)
        val temp =
            when {
                tfa -> ((raw and 2047) - 400) / 10.0
                w.bitCount == 47 -> (raw - 400) / 10.0
                else -> (if (raw and 2048 != 0) -(raw and 2047) else raw) / 10.0
            }
        if (temp !in -60.0..80.0 || (w.bitCount == 47 && temp !in -40.0..60.0)) return null
        val model =
            when (w.bitCount) {
                48 -> "Fineoffset-WH2"
                47 -> "Fineoffset-WH5"
                49 -> "Fineoffset-TelldusProove"
                else -> if (tfa) "TFA-303225" else "Fineoffset-WH2A"
            }
        return IsmReading(
            IsmFamily.FINE_OFFSET,
            model,
            ((b[0].toInt() and 15) shl 4) or ((b[1].toInt() ushr 4) and 15),
            null,
            temp,
            humidity.takeUnless { it == 255 },
            if (tfa) raw and 2048 == 0 else null,
            null,
            IsmIntegrity.CRC8,
            n,
            w,
        )
    }

    private fun auriolVauno(w: IsmBits, n: Int): IsmReading? {
        if (w.bitCount != 42) return null
        val auriolCompatible = w.bits(31, 1) == 0 && w.bits(32, 4) == 4
        if (n < (if (auriolCompatible) 2 else 4)) return null
        val sum = (0 until 9).sumOf { w.bits(it * 4, 4) }
        if (sum == 0 || (sum and 63) != w.bits(36, 6)) return null
        val channel = w.bits(10, 2) + 1
        val raw = w.bits(12, 12)
        val temp = (if (raw and 2048 != 0) raw - 4096 else raw) / 10.0
        val humidity = w.bits(24, 7)
        if (channel > 3 || temp !in -60.0..80.0 || humidity > 100) return null
        // AHFL and EN8822C have overlapping valid wire formats but different battery bits.
        // Only report a battery value when the applicable interpretations agree.
        val vaunoBattery = w.bits(35, 1) == 0
        val battery = vaunoBattery.takeIf { !auriolCompatible || it == (w.bits(8, 1) != 0) }
        return IsmReading(
            IsmFamily.AURIOL_VAUNO,
            "Auriol/Vauno-TH",
            w.bits(0, 8),
            channel,
            temp,
            humidity,
            battery,
            null,
            IsmIntegrity.CHECKSUM,
            n,
            w,
        )
    }

    private fun bresser(w: IsmBits, n: Int): IsmReading? {
        if (w.bitCount !in 40..42 || n < 3) return null
        // Demodulation here records physical long=1, already uninverted bytes.
        val b = (0..4).map { w.bits(it * 8, 8) }
        if ((b.take(4).sum() and 255) != b[4]) return null
        val channel = (b[1] ushr 4) and 3
        val h = b[3]
        val fahrenheit = (((b[1] and 15) shl 8) + b[2] - 900) / 10.0
        if (channel == 0 || h > 100 || fahrenheit !in -20.0..160.0) return null
        return IsmReading(
            IsmFamily.BRESSER_3CH,
            "Bresser-3CH",
            b[0],
            channel,
            (fahrenheit - 32) * 5 / 9,
            h,
            b[1] and 128 == 0,
            b[1] and 64 != 0,
            IsmIntegrity.CHECKSUM,
            n,
            w,
        )
    }
}
