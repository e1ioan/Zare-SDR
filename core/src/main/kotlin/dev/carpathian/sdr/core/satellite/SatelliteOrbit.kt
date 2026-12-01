package dev.carpathian.sdr.core.satellite

import java.time.Instant
import kotlin.math.*
import org.orekit.frames.Frame
import org.orekit.propagation.analytical.tle.TLE
import org.orekit.propagation.analytical.tle.TLEPropagator
import org.orekit.time.*

/** Isolated time context: no global data loader, network, or downloaded EOP dependency. */
internal object OrbitTime {
    // IERS Bulletin C leap history; table last checked 2026-11-12. No announced 2026 leap.
    // Entries before 1972 are deliberately outside the supported imported epoch range.
    private val dates =
        listOf(
            "1972-01-01",
            "1972-07-01",
            "1973-01-01",
            "1974-01-01",
            "1975-01-01",
            "1976-01-01",
            "1977-01-01",
            "1978-01-01",
            "1979-01-01",
            "1980-01-01",
            "1981-07-01",
            "1982-07-01",
            "1983-07-01",
            "1985-07-01",
            "1988-01-01",
            "1990-01-01",
            "1991-01-01",
            "1992-07-01",
            "1993-07-01",
            "1994-07-01",
            "1996-01-01",
            "1997-07-01",
            "1999-01-01",
            "2006-01-01",
            "2009-01-01",
            "2012-07-01",
            "2015-07-01",
            "2017-01-01",
        )
    val scales: TimeScales =
        TimeScales.of(
            dates.mapIndexed { i, d ->
                OffsetModel(
                    java.time.LocalDate.parse(d).let {
                        DateComponents(it.year, it.monthValue, it.dayOfMonth)
                    },
                    10 + i,
                )
            }
        ) { _, _ ->
            emptyList()
        }

    fun date(t: Instant) = AbsoluteDate(t.toString().removeSuffix("Z"), scales.utc)
}

/**
 * Orekit's SGP4/SDP4 emits TEME metres and metres/second, with its WGS72 gravity model. Geometry:
 * Vallado GMST82 TEME→PEF, UT1≈UTC, zero polar motion. WGS84 observer. This bounds absolute
 * pointing precision; it is not an EOP/precision-navigation solution. Each instance owns its
 * mutable propagator; callers must not share it unsynchronized.
 */
class SatelliteOrbit(val elements: OrbitElements) {
    private val tle =
        TLE(
            elements.catalogNumber,
            'U',
            2000,
            1,
            "",
            0,
            0,
            OrbitTime.date(Instant.parse(elements.epochUtc)),
            elements.meanMotionRevDay * 2 * PI / 86400,
            elements.meanMotionDot * 2 * PI / (86400.0 * 86400),
            elements.meanMotionDdot * 2 * PI / 86400.0.pow(3),
            elements.eccentricity,
            Math.toRadians(elements.inclinationDeg),
            Math.toRadians(elements.perigeeDeg),
            Math.toRadians(elements.raanDeg),
            Math.toRadians(elements.anomalyDeg),
            0,
            elements.bstar,
            OrbitTime.scales.utc,
        )
    private val propagator = TLEPropagator.selectExtrapolator(tle, Frame.getRoot())

    @Synchronized
    fun teme(t: Instant): DoubleArray {
        val pv = propagator.getPVCoordinates(OrbitTime.date(t))
        return doubleArrayOf(
                pv.position.x,
                pv.position.y,
                pv.position.z,
                pv.velocity.x,
                pv.velocity.y,
                pv.velocity.z,
            )
            .also { require(it.all(Double::isFinite)) { "Invalid propagated orbit" } }
    }

    fun look(t: Instant, observer: Observer): LookAngle = geometry(t, teme(t), observer)

    companion object {
        /** Position/velocity in TEME SI units; public for independently validated fixtures. */
        fun geometry(t: Instant, pv: DoubleArray, o: Observer): LookAngle {
            require(pv.size == 6 && pv.all(Double::isFinite))
            val jd = t.epochSecond / 86400.0 + t.nano / 86400e9 + 2440587.5
            val centuries = (jd - 2451545.0) / 36525
            val gmst =
                Math.toRadians(
                    (280.46061837 +
                        360.98564736629 * (jd - 2451545) +
                        0.000387933 * centuries * centuries - centuries.pow(3) / 38710000) % 360
                )
            val c = cos(gmst)
            val s = sin(gmst)
            val x = c * pv[0] + s * pv[1]
            val y = -s * pv[0] + c * pv[1]
            val z = pv[2]
            val omega = 7.29211514670698e-5
            val vx = c * pv[3] + s * pv[4] + omega * y
            val vy = -s * pv[3] + c * pv[4] - omega * x
            val vz = pv[5]
            val lat = Math.toRadians(o.latitude)
            val lon = Math.toRadians(o.longitude)
            val a = 6378137.0
            val e2 = 6.6943799901413165e-3
            val n = a / sqrt(1 - e2 * sin(lat).pow(2))
            val dx = x - (n + o.altitudeM) * cos(lat) * cos(lon)
            val dy = y - (n + o.altitudeM) * cos(lat) * sin(lon)
            val dz = z - (n * (1 - e2) + o.altitudeM) * sin(lat)
            val range = sqrt(dx * dx + dy * dy + dz * dz)
            require(range > 0)
            val east = -sin(lon) * dx + cos(lon) * dy
            val north = -sin(lat) * cos(lon) * dx - sin(lat) * sin(lon) * dy + cos(lat) * dz
            val up = cos(lat) * cos(lon) * dx + cos(lat) * sin(lon) * dy + sin(lat) * dz
            var sublat = atan2(z, hypot(x, y))
            repeat(8) {
                val nn = a / sqrt(1 - e2 * sin(sublat).pow(2))
                sublat = atan2(z + e2 * nn * sin(sublat), hypot(x, y))
            }
            return LookAngle(
                t,
                (Math.toDegrees(atan2(east, north)) + 360) % 360,
                Math.toDegrees(asin((up / range).coerceIn(-1.0, 1.0))),
                range / 1000,
                (dx * vx + dy * vy + dz * vz) / range / 1000,
                Math.toDegrees(sublat),
                Math.toDegrees(atan2(y, x)),
            )
        }

        fun splitDateline(points: List<LookAngle>): List<List<LookAngle>> {
            val segments = mutableListOf<MutableList<LookAngle>>()
            points.forEach { point ->
                if (
                    segments.isEmpty() ||
                        abs(point.longitudeDeg - segments.last().last().longitudeDeg) > 180
                )
                    segments += mutableListOf<LookAngle>()
                segments.last() += point
            }
            return segments
        }
    }
}
