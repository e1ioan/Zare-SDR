package dev.carpathian.sdr.core.satellite.pointing

import dev.carpathian.sdr.core.satellite.Observer
import io.github.cosinekitty.astronomy.*
import io.github.cosinekitty.astronomy.Observer as SkyObserver
import io.github.cosinekitty.astronomy.Vector as SkyVector
import java.time.Instant
import kotlin.math.*

data class PointingStar(
    val id: String,
    val name: String,
    val raHours: Double,
    val dec: Double,
    val magnitude: Double,
    val pmRaCosDec: Double,
    val pmDec: Double,
)

data class SkyReference(val id: String, val name: String, val direction: AzEl)

/** Offline, airless topocentric references. This wrapper serializes access to the pinned engine. */
object ReferenceSky {
    val stars: List<PointingStar> by lazy {
        checkNotNull(javaClass.getResourceAsStream("/pointing/stars.csv"))
            .bufferedReader()
            .useLines { rows ->
                rows
                    .drop(1)
                    .filter(String::isNotBlank)
                    .map { line ->
                        val c = line.split(',')
                        PointingStar(
                            "HIP${c[0]}",
                            c[1],
                            c[2].toDouble(),
                            c[3].toDouble(),
                            c[4].toDouble(),
                            c[5].toDouble(),
                            c[6].toDouble(),
                        )
                    }
                    .toList()
                    .also { check(it.size == 21) }
            }
    }

    fun supported(time: Instant) =
        time >= Instant.parse("2000-01-01T00:00:00Z") &&
            time < Instant.parse("2051-01-01T00:00:00Z")

    @Synchronized
    fun position(id: String, time: Instant, site: Observer): SkyReference {
        require(supported(time)) { "Reference model supports 2000–2050; check the phone clock" }
        val t = Time.fromMillisecondsSince1970(time.toEpochMilli())
        val observer = SkyObserver(site.latitude, site.longitude, site.altitudeM)
        val equatorial =
            when (id) {
                "Sun",
                "Moon" ->
                    equator(
                        if (id == "Sun") Body.Sun else Body.Moon,
                        t,
                        observer,
                        EquatorEpoch.OfDate,
                        Aberration.Corrected,
                    )
                else -> {
                    val s = stars.first { it.id == id }
                    val a = rad(s.raHours * 15)
                    val d = rad(s.dec)
                    val v = V(cos(d) * cos(a), cos(d) * sin(a), sin(d))
                    val east = V(-sin(a), cos(a), 0.0)
                    val north = V(-cos(a) * sin(d), -sin(a) * sin(d), cos(d))
                    val years = (time.epochSecond - 946728000L + time.nano / 1e9) / 31557600.0
                    val unit =
                        (v +
                                east * (rad(s.pmRaCosDec / 3_600_000) * years) +
                                north * (rad(s.pmDec / 3_600_000) * years))
                            .unit()
                    rotationEqjEqd(t).rotate(SkyVector(unit.x, unit.y, unit.z, t)).toEquatorial()
                }
            }
        val h = horizon(t, observer, equatorial.ra, equatorial.dec, Refraction.None)
        return SkyReference(
            id,
            if (id == "Sun" || id == "Moon") id else stars.first { it.id == id }.name,
            AzEl(h.azimuth, h.altitude),
        )
    }

    fun aboveHorizon(time: Instant, site: Observer): List<SkyReference> =
        (listOf("Sun", "Moon") + stars.map { it.id })
            .map { position(it, time, site) }
            .filter { it.direction.elevation > 0 }
            .sortedBy { it.name }
}
