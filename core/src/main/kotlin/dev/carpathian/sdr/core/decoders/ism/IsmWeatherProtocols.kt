package dev.carpathian.sdr.core.decoders.ism

import kotlin.math.roundToInt

/**
 * Independent field parsers for selected weather-sensor wire layouts. Reference: the protocol
 * descriptions and fixtures in the pinned rtl_433 oracle (tools/ism/NOTICE.md). A length/integrity
 * test is always performed before reporting any measurement.
 */
internal object IsmWeatherProtocols {
    private fun signed12(v: Int) = (if (v >= 2048) v - 4096 else v) / 10.0

    private fun reverse(v: Int, n: Int) = Integer.reverse(v) ushr (32 - n)

    private fun octets(w: IsmBits, n: Int, start: Int = 0) =
        IntArray(n) { w.bits(start + it * 8, 8) }

    private fun IntArray.bytes() = ByteArray(size) { this[it].toByte() }

    private fun digest(
        w: IsmBits,
        length: Int,
        generator: Int,
        initial: Int,
        reflected: Boolean = false,
    ): Int {
        var key = initial
        var sum = 0
        for (i in 0 until length) {
            val pos = if (reflected) length - 1 - i else i
            if (w.bits(pos, 1) != 0) sum = sum xor key
            key =
                if (reflected) ((key shl 1) xor (if (key and 128 != 0) generator else 0)) and 255
                else (key ushr 1) xor (if (key and 1 != 0) generator else 0)
        }
        return sum
    }

    fun decode(f: IsmFamily, w: IsmBits, n: Int, rowCount: Int): IsmReading? {
        fun reading(
            model: String,
            id: Int,
            channel: Int?,
            temp: Double?,
            h: Int?,
            battery: Boolean?,
            button: Boolean?,
            integrity: IsmIntegrity = IsmIntegrity.CHECKSUM,
        ): IsmReading? {
            if (temp != null && temp !in -100.0..140.0 || h != null && h !in 0..100) return null
            return IsmReading(f, model, id, channel, temp, h, battery, button, integrity, n, w)
        }
        when (f) {
            IsmFamily.PROLOGUE -> {
                if (
                    n < 4 ||
                        w.bitCount !in 36..37 ||
                        (w.bitCount == 37 && w.bits(36, 1) != 0) ||
                        w.bits(0, 4) !in listOf(5, 9)
                )
                    return null
                val h = w.bits(28, 8)
                val t = signed12(w.bits(16, 12))
                if (t !in -60.0..80.0) return null
                return reading(
                    "Prologue-TH",
                    w.bits(4, 8),
                    w.bits(14, 2) + 1,
                    t,
                    h.takeUnless { it == 204 },
                    w.bits(12, 1) != 0,
                    w.bits(13, 1) != 0,
                    IsmIntegrity.REPEATED_NO_CHECKSUM,
                )
            }
            IsmFamily.TFA_TWIN_PLUS -> {
                if (w.bitCount != 36 || n < 2 || w.bits(31, 1) != 1) return null
                val checksum = (0 until 8).sumOf { reverse(w.bits(it * 4, 4), 4) } and 15
                if (checksum != reverse(w.bits(32, 4), 4)) return null
                val sign = w.bits(21, 3)
                if (sign != 0 && sign != 7) return null
                val id = reverse(w.bits(0, 4), 4) or (reverse(w.bits(6, 2), 2) shl 4)
                return reading(
                    "TFA-TwinPlus",
                    id,
                    w.bits(4, 2),
                    (reverse(w.bits(12, 9), 9) - if (sign == 7) 512 else 0) / 10.0,
                    reverse(w.bits(24, 7), 7) - 28,
                    w.bits(8, 1) == 0,
                    null,
                )
            }
            IsmFamily.AURIOL_AFW2A1 -> {
                if (w.bitCount != 36 || n < 10 || w.bits(24, 4) != 10 || w.bits(10, 2) > 2)
                    return null
                val t = signed12(w.bits(12, 12))
                if (t !in -51.1..76.7) return null
                return reading(
                    "Auriol-AFW2A1",
                    w.bits(0, 8),
                    w.bits(10, 2) + 1,
                    t,
                    w.bits(28, 8),
                    w.bits(8, 1) != 0,
                    w.bits(9, 1) != 0,
                    IsmIntegrity.REPEATED_NO_CHECKSUM,
                )
            }
            IsmFamily.AURIOL_AFT77B2 -> {
                if (w.bitCount != 68 || w.bits(0, 12) != 0xa5c) return null
                val b = octets(w, 8, 4)
                val payload = IsmBits(b.take(6).toIntArray().bytes(), 48)
                if ((b.take(6).sum() and 255) != b[6] || digest(payload, 48, 0x83, 0xec) != b[7])
                    return null
                val digits = (8..10).map { w.bits(it * 4, 4) }
                if (digits.any { it > 9 }) return null
                val t =
                    (digits[0] * 100 + digits[1] * 10 + digits[2]) / 10.0 *
                        if (w.bits(28, 1) != 0) -1 else 1
                return reading("Auriol-AFT77B2", b[1], null, t, null, null, null)
            }
            IsmFamily.GT_WT02 -> {
                if (w.bitCount !in listOf(37, 39) || n < 2) return null
                val p = w.bitCount - 37
                val sum = (0 until 7).sumOf { w.bits(p + it * 4, 4) } + w.bits(p + 28, 3) * 2
                if (sum == 0 || (sum and 63) != w.bits(p + 31, 6)) return null
                val t = signed12(w.bits(p + 12, 12))
                val h = w.bits(p + 24, 7)
                if (
                    w.bits(p + 10, 2) > 2 ||
                        t !in -20.0..60.0 ||
                        h !in 20..90 && h != 10 && h != 110
                )
                    return null
                return reading(
                    "GT-WT02",
                    w.bits(p, 8),
                    w.bits(p + 10, 2) + 1,
                    t,
                    when (h) {
                        10 -> 0
                        110 -> 100
                        else -> h
                    },
                    w.bits(p + 8, 1) == 0,
                    w.bits(p + 9, 1) != 0,
                )
            }
            IsmFamily.AURIOL_HG02832,
            IsmFamily.GT_WT03 -> {
                if (
                    f == IsmFamily.AURIOL_HG02832 && w.bitCount != 40 ||
                        f == IsmFamily.GT_WT03 && w.bitCount != 41
                )
                    return null
                val b = octets(w, 5)
                if (b.all { it == 0 } || w.bits(18, 2) > 2) return null
                val x = b[0] xor b[1] xor b[2] xor b[3]
                val gt = f == IsmFamily.GT_WT03
                if (gt) {
                    if (w.bits(40, 1) != 0 || n * 2 <= rowCount) return null
                    var check = 0x2d
                    val weights = intArrayOf(0, 128, 64, 32, 16, 136, 196, 98)
                    for (i in 0..7) if (x and (128 ushr i) != 0) check = check xor weights[i]
                    if (check != b[4]) return null
                    if (b[1] !in 20..95 && b[1] != 10 && b[1] != 110) return null
                } else if (IsmProtocol.crc8(byteArrayOf(x.toByte()), 0x53) != b[4]) return null
                val t = signed12(w.bits(20, 12))
                if (t !in -50.1..70.1) return null
                return reading(
                    if (gt) "GT-WT03" else "Auriol-HG02832",
                    b[0],
                    w.bits(18, 2) + 1,
                    t,
                    if (gt)
                        when (b[1]) {
                            10 -> 0
                            110 -> 100
                            else -> b[1]
                        }
                    else b[1],
                    w.bits(16, 1) == 0,
                    w.bits(17, 1) != 0,
                )
            }
            IsmFamily.LACROSSE_TX141 -> {
                if (w.bitCount in 64..65) {
                    if (n < 2 || w.bits(0, 5) != 1 || IsmProtocol.crc8(octets(w, 8).bytes()) != 0)
                        return null
                    val type = w.bits(28, 4)
                    val a = w.bits(32, 12)
                    val b = w.bits(44, 12)
                    val r =
                        reading(
                            "LaCrosse-TX141W",
                            w.bits(5, 19),
                            w.bits(26, 2),
                            if (type == 1) (a - 500) / 10.0 else null,
                            if (type == 1) b else null,
                            w.bits(24, 1) == 0,
                            w.bits(25, 1) != 0,
                            IsmIntegrity.CRC8,
                        ) ?: return null
                    return when (type) {
                        1 -> r.takeIf { a in 100..1900 }
                        2 ->
                            r.copy(windAverageMps = a / 36.0, windDirectionDegrees = b.toDouble())
                                .takeIf { b < 360 }
                        else -> null
                    }
                }
                if (w.bitCount !in listOf(32, 33, 37, 40, 41) || w.bits(0, 8) == 0) return null
                val th = w.bitCount >= 40
                if (th) {
                    if (digest(w, 32, 0x31, 0xf4, true) != w.bits(32, 8)) return null
                } else if (n < if (rowCount > 5) 5 else 3) return null
                val t = (w.bits(12, 12) - 500) / 10.0
                val h = if (th) w.bits(24, 8) else null
                if (t !in -40.0..140.0 || h == 0) return null
                return reading(
                    when (w.bitCount) {
                        32 -> "LaCrosse-TX141B"
                        33 -> "LaCrosse-TX141Bv3"
                        37 -> "LaCrosse-TX141Bv2"
                        else -> "LaCrosse-TX141THBv2"
                    },
                    w.bits(0, 8),
                    if (w.bitCount == 32) null else w.bits(10, 2),
                    t,
                    h,
                    (w.bits(8, 1) != 0) != th,
                    w.bits(9, 1) != 0,
                    if (th) IsmIntegrity.CHECKSUM else IsmIntegrity.REPEATED_NO_CHECKSUM,
                )
            }
            IsmFamily.ACURITE_606 -> {
                if (
                    w.bitCount !in 32..33 ||
                        n < 3 ||
                        w.bits(0, 24) == 0 ||
                        digest(w, 24, 0x98, 0xf1) != w.bits(24, 8) ||
                        w.bits(10, 2) > 2
                )
                    return null
                val t = signed12(w.bits(12, 12))
                if (t !in -60.0..80.0) return null
                return reading(
                    "Acurite-606TX",
                    w.bits(0, 8),
                    w.bits(10, 2) + 1,
                    t,
                    null,
                    w.bits(8, 1) != 0,
                    w.bits(9, 1) != 0,
                )
            }
            IsmFamily.ACURITE_TOWER -> {
                if (w.bitCount !in 56..57) return null
                val b = octets(w, 7)
                if (
                    b[2] and 63 != 4 ||
                        b.take(6).sum() and 255 != b[6] ||
                        (2..5).any { Integer.bitCount(b[it]) % 2 != 0 }
                )
                    return null
                // A/B/C are represented as channels 1/2/3, not the encoded bit pattern.
                val ch =
                    when (b[0] ushr 6) {
                        3 -> 1
                        2 -> 2
                        0 -> 3
                        else -> return null
                    }
                val t = (((b[4] and 127) * 128 + (b[5] and 127)) - 1000) / 10.0
                if (t !in -40.0..70.0) return null
                return reading(
                    "Acurite-Tower",
                    w.bits(2, 14),
                    ch,
                    t,
                    (b[3] and 127).takeUnless { it == 127 },
                    b[2] and 64 != 0,
                    null,
                )
            }
            IsmFamily.ACURITE_986 -> {
                if (w.bitCount !in 40..43) return null
                val b = IntArray(5) { reverse(w.bits(it * 8, 8), 8) }
                if (b.take(3).all { it == 0 } || b.take(3).all { it == 255 }) return null
                var crc = 0
                for (i in 0..3) {
                    crc = crc xor b[i]
                    repeat(8) { crc = (crc ushr 1) xor (if (crc and 1 != 0) 0xe0 else 0) }
                }
                if (crc != b[4]) return null
                val fahr = (b[0] and 127) * if (b[0] and 128 != 0) -1 else 1
                return reading(
                    "Acurite-986",
                    b[1] * 256 + b[2],
                    (b[3] and 1) + 1,
                    (fahr - 32) * 5 / 9.0,
                    null,
                    b[3] and 2 == 0,
                    null,
                    IsmIntegrity.CRC8,
                )
            }
            IsmFamily.WH1050 -> {
                val p = if (w.bitCount == 79) 7 else 8
                if (w.bitCount !in 79..80 || w.bits(0, p) != (1 shl p) - 1) return null
                val b = octets(w, 9, p)
                if (b[0] ushr 4 != 5 || IsmProtocol.crc8(b.bytes()) != 0) return null
                val t = (((b[1] and 3) * 256 + b[2]) - 400) / 10.0
                val r =
                    reading(
                        "Fineoffset-WH1050",
                        w.bits(p + 4, 8),
                        null,
                        t,
                        b[3],
                        b[1] and 4 == 0,
                        null,
                        IsmIntegrity.CRC8,
                    ) ?: return null
                return r.copy(
                    windAverageMps = b[4] * 0.34,
                    windGustMps = b[5] * 0.34,
                    rainTotalMm = (b[6] * 256 + b[7]) * 0.3,
                )
            }
            IsmFamily.WH1080 -> {
                val p = if (w.bitCount == 87) 7 else 8
                if (w.bitCount !in 87..99 || w.bits(0, p) != (1 shl p) - 1) return null
                val b = octets(w, 10, p)
                if (b[0] ushr 4 != 10 || IsmProtocol.crc8(b.bytes()) != 0) return null
                val t = (((b[1] and 3) * 256 + b[2]) - 400) / 10.0
                val r =
                    reading(
                        "Fineoffset-WHx080",
                        w.bits(p + 4, 8),
                        null,
                        t,
                        b[3],
                        b[8] ushr 4 != 1,
                        null,
                        IsmIntegrity.CRC8,
                    ) ?: return null
                return r.copy(
                    windAverageMps = b[4] * 0.34,
                    windGustMps = b[5] * 0.34,
                    windDirectionDegrees = ((b[8] and 15) * 22.5).roundToInt().toDouble(),
                    rainTotalMm = ((b[6] and 15) * 256 + b[7]) * 0.3,
                )
            }
            else -> return null
        }
    }
}
