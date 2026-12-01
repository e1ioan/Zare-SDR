package dev.carpathian.sdr.core.satellite.pointing

import dev.carpathian.sdr.core.satellite.Observer
import kotlin.math.*

/** Elevation is unknown for a map landmark, not fabricated as zero. */
data class CalibrationReference(val azimuth: Double, val elevation: Double?)

data class CalibrationMeasurement(
    val heading: Double,
    val pitch: Double,
    val problem: String? = null,
)

object PointingCalibrationSolver {
    fun measure(
        samples: List<PointingPose>,
        nowNanos: Long,
        declination: Double,
        reference: CalibrationReference,
        mountPitch: Boolean,
        previousPitch: Double = 0.0,
    ): CalibrationMeasurement {
        fun reject(s: String) = CalibrationMeasurement(0.0, previousPitch, s)
        if (samples.size !in 20..80) return reject("Hold steady for a complete measurement")
        if (!reference.azimuth.isFinite() || !declination.isFinite())
            return reject("Reference unavailable")
        if (
            reference.elevation != null &&
                (reference.elevation !in 10.0..75.0 || !reference.elevation.isFinite())
        )
            return reject("Choose a reference between 10° and 75° elevation")
        if (mountPitch && reference.elevation == null)
            return reject("A landmark has no measured elevation")
        if (samples.any { it.accuracy < 2 })
            return reject("Compass accuracy is low; calibrate away from the assembly")
        if (!samples.last().usable(nowNanos)) return reject("Orientation is stale")
        if (
            samples.zipWithNext().any { (a, b) ->
                b.timestampNanos <= a.timestampNanos ||
                    b.timestampNanos - a.timestampNanos > 200_000_000
            }
        )
            return reject("Sensor delivery was interrupted")
        if (
            samples.last().timestampNanos - samples.first().timestampNanos !in
                1_000_000_000L..3_000_000_000L
        )
            return reject("Measurement window is incomplete")
        return try {
            samples.forEach { it.rotation.checked() }
            fun averageColumn(i: Int) =
                samples.map { it.rotation.column(i) }.reduce(V::plus) * (1.0 / samples.size)
            val x = averageColumn(0).unit()
            val y0 = averageColumn(1)
            val y = (y0 - x * x.dot(y0)).unit()
            val z = x.cross(y).unit()
            val mean = Rotation(listOf(x.x, y.x, z.x, x.y, y.y, z.y, x.z, y.z, z.z)).checked()
            if (
                samples.any { s ->
                    (0..2).any { i ->
                        deg(
                            acos(
                                s.rotation.column(i).unit().dot(mean.column(i)).coerceIn(-1.0, 1.0)
                            )
                        ) > 3.0
                    }
                }
            )
                return reject("Too much movement; hold the antenna steady")
            var pitch = previousPitch
            if (mountPitch) {
                val horizontalRight = V(y.y, -y.x, 0.0).unit()
                val zeroRollUp = horizontalRight.cross(y).unit()
                val roll = deg(atan2(x.dot(zeroRollUp), x.dot(horizontalRight)))
                if (abs(roll) > 10.0 || z.z < 0.15)
                    return reject("Keep the screen up and roll within 10° for pitch calibration")
                val scale = hypot(y.z, z.z)
                val desired = sin(rad(checkNotNull(reference.elevation))) / scale
                if (abs(desired) > 1) return reject("Reference cannot constrain this mounting")
                pitch = deg(asin(desired) - atan2(y.z, z.z))
                if (pitch !in -30.0..30.0) return reject("Mounting pitch exceeds ±30°")
            }
            val boom =
                trueBoom(mean, declination, PointingCalibration(pitchDegrees = pitch)).direction()
            if (abs(boom.elevation) > 80) return reject("Azimuth is unstable near zenith")
            CalibrationMeasurement(signedBearing(reference.azimuth - boom.azimuth), pitch)
        } catch (_: IllegalArgumentException) {
            reject("Invalid orientation")
        }
    }
}

data class LandmarkDirection(val azimuth: Double, val distanceM: Double)

/** Vincenty inverse on WGS84, limited to useful nearby landmarks; no guessed elevation. */
fun landmarkDirection(observer: Observer, latitude: Double, longitude: Double): LandmarkDirection {
    require(
        latitude.isFinite() &&
            latitude in -90.0..90.0 &&
            longitude.isFinite() &&
            longitude in -180.0..180.0
    )
    val f = 1 / 298.257223563
    val a = 6378137.0
    val b = a * (1 - f)
    val u1 = atan((1 - f) * tan(rad(observer.latitude)))
    val u2 = atan((1 - f) * tan(rad(latitude)))
    val l = rad(signedBearing(longitude - observer.longitude))
    var lambda = l
    var sigma = 0.0
    var sinSigma = 0.0
    var cosSigma = 0.0
    var cosSqAlpha = 0.0
    var cos2 = 0.0
    var converged = false
    for (i in 0..99) {
        sinSigma = hypot(cos(u2) * sin(lambda), cos(u1) * sin(u2) - sin(u1) * cos(u2) * cos(lambda))
        require(sinSigma > 1e-12) { "Choose a landmark at least 200 m away" }
        cosSigma = sin(u1) * sin(u2) + cos(u1) * cos(u2) * cos(lambda)
        sigma = atan2(sinSigma, cosSigma)
        val sinAlpha = cos(u1) * cos(u2) * sin(lambda) / sinSigma
        cosSqAlpha = 1 - sinAlpha * sinAlpha
        cos2 = if (cosSqAlpha > 1e-12) cosSigma - 2 * sin(u1) * sin(u2) / cosSqAlpha else 0.0
        val c = f / 16 * cosSqAlpha * (4 + f * (4 - 3 * cosSqAlpha))
        val next =
            l +
                (1 - c) *
                    f *
                    sinAlpha *
                    (sigma + c * sinSigma * (cos2 + c * cosSigma * (-1 + 2 * cos2 * cos2)))
        if (abs(next - lambda) < 1e-12) {
            lambda = next
            converged = true
            break
        }
        lambda = next
    }
    require(converged) { "Choose a nearer landmark" }
    val us = cosSqAlpha * (a * a - b * b) / (b * b)
    val aa = 1 + us / 16384 * (4096 + us * (-768 + us * (320 - 175 * us)))
    val bb = us / 1024 * (256 + us * (-128 + us * (74 - 47 * us)))
    val ds =
        bb *
            sinSigma *
            (cos2 +
                bb / 4 *
                    (cosSigma * (-1 + 2 * cos2 * cos2) -
                        bb / 6 * cos2 * (-3 + 4 * sinSigma * sinSigma) * (-3 + 4 * cos2 * cos2)))
    val distance = b * aa * (sigma - ds)
    require(distance in 200.0..200000.0) {
        "Choose a visible landmark between 200 m and 200 km away"
    }
    return LandmarkDirection(
        wrapBearing(
            deg(atan2(cos(u2) * sin(lambda), cos(u1) * sin(u2) - sin(u1) * cos(u2) * cos(lambda)))
        ),
        distance,
    )
}
