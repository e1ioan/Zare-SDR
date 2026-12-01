package dev.carpathian.sdr.core.decoders.ism

/** Bounded recovered binary symbols. Polarity is a receiver choice, never a data-bit repair. */
internal class FskWire(
    private val bits: BooleanArray,
    val count: Int,
    private val inverted: Boolean,
) {
    fun bit(i: Int): Boolean = bits[i] xor inverted

    fun read(at: Int, n: Int): Int {
        require(n in 0..24 && at >= 0 && at <= count - n)
        var v = 0
        for (i in at until at + n) v = (v shl 1) or if (bit(i)) 1 else 0
        return v
    }

    fun bytes(at: Int, n: Int): ByteArray? =
        if (at < 0 || n < 0 || at > count - n * 8) null
        else ByteArray(n) { read(at + it * 8, 8).toByte() }

    fun nextSync(pattern: Int, width: Int, from: Int): Int {
        if (from < 0 || from > count - width) return -1
        val mask = (1 shl width) - 1
        var v = read(from, width)
        var p = from
        while (true) {
            if (v == pattern) return p
            if (p + width >= count) return -1
            v = ((v shl 1) or if (bit(p + width)) 1 else 0) and mask
            p++
        }
    }
}

/** Fixed payload layouts selected only after observed FSK sync and full integrity checks. */
internal object IsmFskWeatherProtocols {
    private fun bcd(v: Int) = v ushr 4 <= 9 && v and 15 <= 9

    private fun decimal(v: Int) = (v ushr 4) * 10 + (v and 15)

    private fun octets(b: ByteArray) = IntArray(b.size) { b[it].toInt() and 255 }

    fun wh51(b: ByteArray): IsmReading? {
        if (b.size != 14) return null
        val a = octets(b)
        if (
            a[0] != 0x51 ||
                a[6] > 100 ||
                (a.take(13).sum() and 255) != a[13] ||
                IsmProtocol.crc8(b.copyOfRange(0, 12)) != a[12]
        )
            return null
        val id = (a[1] shl 16) or (a[2] shl 8) or a[3]
        return IsmReading(
            IsmFamily.ECOWITT_WH51,
            "Fineoffset-WH51",
            id,
            null,
            null,
            null,
            null,
            null,
            IsmIntegrity.CRC8,
            1,
            IsmBits(b, 112),
            soilMoisturePercent = a[6],
            batteryVolts = (a[4] and 31) / 10.0,
        )
    }

    fun bresser5(b: ByteArray): IsmReading? {
        if (b.size != 26) return null
        val a = octets(b)
        if (
            (0 until 13).any { a[it] xor a[it + 13] != 255 } ||
                (14..25).sumOf { Integer.bitCount(a[it]) } != a[13]
        )
            return null
        val type = a[15] and 127
        val temp =
            if (bcd(a[20]) && a[21] and 15 <= 9)
                (decimal(a[20]) + (a[21] and 15) * 100) / 10.0 * if (a[25] and 15 != 0) -1 else 1
            else null
        val h = if (bcd(a[22])) decimal(a[22]) else null
        val rain =
            if (bcd(a[23]) && bcd(a[24])) (decimal(a[23]) + 100 * decimal(a[24])) / 10.0 else null
        val gauge = type in 0x39..0x3b
        val avg =
            if (!gauge && bcd(a[18]) && a[19] and 15 <= 9)
                (decimal(a[18]) + (a[19] and 15) * 100) / 10.0
            else null
        return IsmReading(
            IsmFamily.BRESSER_FSK,
            if (gauge) "Bresser-ProRainGauge" else "Bresser-5in1",
            a[14],
            null,
            temp,
            if (gauge) null else h,
            a[25] and 128 == 0,
            null,
            IsmIntegrity.CHECKSUM,
            1,
            IsmBits(b, 208),
            windAverageMps = avg,
            windGustMps = if (gauge) null else ((a[17] and 15) * 256 + a[16]) / 10.0,
            windDirectionDegrees = if (gauge) null else (a[17] ushr 4) * 22.5,
            rainTotalMm = rain?.let { if (gauge) it * 2.5 else it },
            sensorType = type,
        )
    }

    fun bresser6(b: ByteArray): IsmReading? {
        if (b.size != 18) return null
        val a = octets(b)
        var key = 0x5412
        var digest = 0
        for (i in 2..16) for (bit in 7 downTo 0) {
            if (a[i] and (1 shl bit) != 0) digest = digest xor key
            key = (key ushr 1) xor if (key and 1 != 0) 0x8810 else 0
        }
        if (digest != (a[0] * 256 + a[1]) || (a.drop(2).sum() and 255) != 255) return null
        val id = (a[2] shl 24) or (a[3] shl 16) or (a[4] shl 8) or a[5]
        val type = a[6] ushr 4
        if (type !in 1..4) return null
        val rain = a[16] and 1 != 0
        val tRaw = decimal(a[12]) * 10 + (a[13] ushr 4)
        var t = if (a[13] and 8 != 0) (tRaw - 1000) / 10.0 else tRaw / 10.0
        if (t < -50) t = -tRaw / 10.0
        val temp = if (!rain && bcd(a[12]) && a[13] ushr 4 <= 9 && t in -80.0..100.0) t else null
        val h = if (temp != null && bcd(a[14])) decimal(a[14]) else null
        val moisture =
            if (type == 4 && h != null && h in 1..16)
                intArrayOf(0, 7, 13, 20, 27, 33, 40, 47, 53, 60, 67, 73, 80, 87, 93, 99)[h - 1]
            else null
        val wind = intArrayOf(a[7] xor 255, a[8] xor 255, a[9] xor 255)
        val direction = decimal(a[10]) * 10 + (a[11] ushr 4)
        val windOk =
            type == 1 && wind.all(::bcd) && bcd(a[10]) && a[11] ushr 4 <= 9 && direction < 360
        val r = intArrayOf(a[12] xor 255, a[13] xor 255, a[14] xor 255)
        val total =
            if (type == 1 && rain && r.all(::bcd))
                (decimal(r[0]) * 10000 + decimal(r[1]) * 100 + decimal(r[2])) / 10.0
            else null
        if (temp == null && !windOk && total == null && moisture == null) return null
        return IsmReading(
            IsmFamily.BRESSER_FSK,
            "Bresser-6in1",
            id,
            a[6] and 7,
            temp,
            if (type == 4 || type == 3) null else h,
            if (rain) null else a[13] and 2 != 0,
            null,
            IsmIntegrity.CHECKSUM,
            1,
            IsmBits(b, 144),
            windAverageMps =
                if (windOk) (decimal(wind[2]) * 10 + (wind[1] and 15)) / 10.0 else null,
            windGustMps = if (windOk) (decimal(wind[0]) * 10 + (wind[1] ushr 4)) / 10.0 else null,
            windDirectionDegrees = if (windOk) direction.toDouble() else null,
            rainTotalMm = total,
            soilMoisturePercent = moisture,
            sensorType = type,
        )
    }

    fun find(w: FskWire, soil: Boolean): List<IsmReading> {
        val out = ArrayList<IsmReading>()
        var p = 0
        while (p + 24 <= w.count) {
            p = w.nextSync(0xaa2dd4, 24, p)
            if (p < 0) break
            val start = p + 24
            val r =
                if (soil) w.bytes(start, 14)?.let(::wh51)
                else if (p >= 16 && w.read(p - 16, 16) == 0xaaaa)
                    w.bytes(start, 26)?.let(::bresser5) ?: w.bytes(start, 18)?.let(::bresser6)
                else if (p >= 8 && w.read(p - 8, 8) == 0xaa) w.bytes(start, 18)?.let(::bresser6)
                else null
            if (r != null) {
                out.add(r)
                p = start + r.bits.bitCount
            } else p++
        }
        return out
    }
}
