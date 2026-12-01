package dev.carpathian.sdr.core.decoders.adsb

import kotlin.math.*

/** Immutable wire frame. No implicit bit correction. */
class ModeSFrame private constructor(private val wire: ByteArray) {
    val hex: String
        get() = wire.joinToString("") { "%02X".format(it.toInt() and 255) }

    val df: Int
        get() = bits(0, 5)

    val syndrome: Int
        get() = crc(wire)

    fun copyBytes() = wire.copyOf()

    internal fun bits(start: Int, length: Int): Int {
        var v = 0
        for (i in start until start + length) v =
            (v shl 1) or ((wire[i / 8].toInt() ushr (7 - i % 8)) and 1)
        return v
    }

    companion object {
        fun fromBytes(bytes: ByteArray): ModeSFrame {
            require(bytes.size == 7 || bytes.size == 14)
            require(bytes.size == (if ((bytes[0].toInt() and 128) != 0) 14 else 7))
            return ModeSFrame(bytes.copyOf())
        }

        fun fromHex(hex: String): ModeSFrame {
            require(hex.length == 14 || hex.length == 28)
            require(hex.all { it in "0123456789abcdefABCDEF" })
            return fromBytes(
                ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
            )
        }

        fun crc(bytes: ByteArray): Int {
            var r = 0
            for (b in bytes) for (i in 7 downTo 0) {
                val top = r and 0x800000
                r = ((r shl 1) and 0xffffff) or ((b.toInt() ushr i) and 1)
                if (top != 0) r = r xor 0xfff409
            }
            return r
        }
    }
}

enum class AltitudeKind {
    BAROMETRIC_FEET,
    GNSS_METRES,
}

data class Altitude(val value: Int, val kind: AltitudeKind)

data class Cpr(val odd: Boolean, val latitude: Int, val longitude: Int, val geometric: Boolean)

sealed interface AdsbReport {
    data class Identity(val callsign: String?, val category: Int) : AdsbReport

    data class Airborne(val cpr: Cpr, val altitude: Altitude?) : AdsbReport

    data class Velocity(
        val groundSpeedKnots: Double?,
        val trackDegrees: Double?,
        val headingDegrees: Double?,
        val airspeedKnots: Int?,
        val trueAirspeed: Boolean?,
        val verticalFeetPerMinute: Int?,
        val verticalBarometric: Boolean,
        val gnssMinusBaroFeet: Int?,
    ) : AdsbReport

    data class Surveillance(val altitude: Altitude?, val squawk: String?) : AdsbReport

    data class Unsupported(val typeCode: Int?) : AdsbReport
}

data class ValidatedModeS(
    val frame: ModeSFrame,
    val icao: String,
    val parity: String,
    val report: AdsbReport,
)

/**
 * DF17 zero syndrome establishes ICAO trust. AP replies require a recently independently validated
 * DF17 address, never a guessed syndrome identity. DF11 only II=0 supported; nonzero II and ALL
 * DF18 are deliberately rejected.
 */
class ModeSParser(private val addressLimit: Int = 1024) {
    init {
        require(addressLimit in 1..4096)
    }

    var crcFailures = 0L
        private set

    var unverifiedParity = 0L
        private set

    var unsupported = 0L
        private set

    private val trusted = LinkedHashMap<Int, Long>()
    private var last = -1L

    fun reset() {
        trusted.clear()
        last = -1
    }

    fun parse(frame: ModeSFrame, sample: Long, rate: Int): ValidatedModeS? {
        require(sample >= 0 && rate > 0)
        if (sample < last) return null
        val ttl = 30L * rate
        trusted.entries.removeAll { sample - it.value > ttl }
        val df = frame.df
        val s = frame.syndrome
        val addr: Int
        val parity: String
        when (df) {
            17 -> {
                if (s != 0) {
                    crcFailures++
                    return null
                }
                addr = frame.bits(8, 24)
                if (addr == 0 || addr == 0xffffff) return null
                if (!trusted.containsKey(addr) && trusted.size == addressLimit)
                    trusted.remove(trusted.keys.first())
                trusted.remove(addr)
                trusted[addr] = sample
                parity = "CRC"
            }
            11 -> {
                if (s != 0) {
                    unverifiedParity++
                    return null
                }
                addr = frame.bits(8, 24)
                if (addr == 0 || addr == 0xffffff) return null
                parity = "PI-II0"
            }
            0,
            4,
            5,
            16,
            20,
            21 -> {
                if (!trusted.containsKey(s)) {
                    unverifiedParity++
                    return null
                }
                addr = s
                parity = "AP-known-ICAO"
            }
            else -> {
                unsupported++
                return null
            }
        }
        last = sample
        return ValidatedModeS(frame, "%06X".format(addr), parity, decode(frame))
    }

    private fun decode(f: ModeSFrame): AdsbReport {
        if (f.df != 17)
            return when (f.df) {
                0,
                4,
                16,
                20 -> AdsbReport.Surveillance(alt13(f.bits(19, 13)), null)
                5,
                21 -> AdsbReport.Surveillance(null, squawk(f.bits(19, 13)))
                else -> AdsbReport.Unsupported(null)
            }
        val tc = f.bits(32, 5)
        return when (tc) {
            in 1..4 -> {
                val s = StringBuilder()
                var valid = true
                for (i in 0..7) {
                    val c = f.bits(40 + 6 * i, 6)
                    s.append(
                        when (c) {
                            in 1..26 -> 'A' + c - 1
                            32 -> ' '
                            in 48..57 -> '0' + c - 48
                            else -> {
                                valid = false
                                '?'
                            }
                        }
                    )
                }
                AdsbReport.Identity(
                    if (valid) s.toString().trim().ifEmpty { null } else null,
                    (tc shl 3) or f.bits(37, 3),
                )
            }
            in 9..18,
            in 20..22 -> {
                val a = f.bits(40, 12)
                val altitude =
                    if (tc >= 20) {
                        if (a == 0) null else Altitude(a, AltitudeKind.GNSS_METRES)
                    } else if (a and 16 != 0)
                        Altitude(
                            ((a and 0xfe0) ushr 1 or (a and 15)) * 25 - 1000,
                            AltitudeKind.BAROMETRIC_FEET,
                        )
                    else null
                AdsbReport.Airborne(
                    Cpr(f.bits(53, 1) != 0, f.bits(54, 17), f.bits(71, 17), tc >= 20),
                    altitude,
                )
            }
            19 -> velocity(f)
            else -> AdsbReport.Unsupported(tc)
        }
    }

    private fun velocity(f: ModeSFrame): AdsbReport {
        val st = f.bits(37, 3)
        if (st !in 1..4) return AdsbReport.Unsupported(19)
        val scale = if (st == 2 || st == 4) 4 else 1
        var speed: Double? = null
        var track: Double? = null
        var heading: Double? = null
        var airspeed: Int? = null
        var tas: Boolean? = null
        if (st <= 2) {
            val ew = f.bits(46, 10)
            val ns = f.bits(57, 10)
            if (ew != 0 && ns != 0) {
                val x = (ew - 1) * scale * (if (f.bits(45, 1) == 0) 1 else -1)
                val y = (ns - 1) * scale * (if (f.bits(56, 1) == 0) 1 else -1)
                speed = hypot(x.toDouble(), y.toDouble())
                if (speed > 0)
                    track = (Math.toDegrees(atan2(x.toDouble(), y.toDouble())) + 360) % 360
            }
        } else {
            if (f.bits(45, 1) != 0) heading = f.bits(46, 10) * 360.0 / 1024
            val a = f.bits(57, 10)
            if (a != 0) {
                airspeed = (a - 1) * scale
                tas = f.bits(56, 1) != 0
            }
        }
        val v = f.bits(69, 9)
        val d = f.bits(81, 7)
        return AdsbReport.Velocity(
            speed,
            track,
            heading,
            airspeed,
            tas,
            if (v == 0) null else (v - 1) * 64 * (if (f.bits(68, 1) == 0) 1 else -1),
            f.bits(67, 1) != 0,
            if (d == 0 || d == 127) null else (d - 1) * 25 * (if (f.bits(80, 1) == 0) 1 else -1),
        )
    }

    private fun alt13(a: Int): Altitude? =
        if (a and 64 == 0 && a and 16 != 0)
            Altitude(
                ((a and 0x1f80) ushr 2 or ((a and 0x20) ushr 1) or (a and 15)) * 25 - 1000,
                AltitudeKind.BAROMETRIC_FEET,
            )
        else null

    private fun squawk(a: Int): String {
        fun b(i: Int) = (a ushr i) and 1
        val x = 4 * b(7) + 2 * b(9) + b(11)
        val y = 4 * b(1) + 2 * b(3) + b(5)
        val z = 4 * b(8) + 2 * b(10) + b(12)
        val w = 4 * b(0) + 2 * b(2) + b(4)
        return "$x$y$z$w"
    }
}

object GlobalCpr {
    private fun nl(lat: Double): Int {
        val a = abs(lat)
        if (a > 87) return 1
        if (a == 87.0) return 2
        return floor(
                2 * PI /
                    acos(
                        (1 - (1 - cos(PI / 30)) / cos(Math.toRadians(a)).pow(2)).coerceIn(-1.0, 1.0)
                    )
            )
            .toInt()
            .coerceIn(1, 59)
    }

    fun position(even: Cpr, odd: Cpr, useOdd: Boolean): Pair<Double, Double>? {
        require(!even.odd && odd.odd)
        if (even.geometric != odd.geometric) return null
        if (
            listOf(even.latitude, even.longitude, odd.latitude, odd.longitude).any {
                it !in 0..131071
            }
        )
            return null
        val e = even.latitude / 131072.0
        val o = odd.latitude / 131072.0
        val j = floor(59 * e - 60 * o + .5).toInt()
        var le = 6 * (Math.floorMod(j, 60) + e)
        var lo = 360.0 / 59 * (Math.floorMod(j, 59) + o)
        if (le >= 270) le -= 360
        if (lo >= 270) lo -= 360
        if (le !in -90.0..90.0 || lo !in -90.0..90.0 || nl(le) != nl(lo)) return null
        val lat = if (useOdd) lo else le
        val n = nl(lat)
        val m =
            floor(even.longitude / 131072.0 * (n - 1) - odd.longitude / 131072.0 * n + .5).toInt()
        val ni = max(n - (if (useOdd) 1 else 0), 1)
        var lon =
            360.0 / ni *
                (Math.floorMod(m, ni) + (if (useOdd) odd.longitude else even.longitude) / 131072.0)
        if (lon >= 180) lon -= 360
        return lat to lon
    }
}
