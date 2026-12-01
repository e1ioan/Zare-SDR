package dev.carpathian.sdr.core.satellite.pointing

import dev.carpathian.sdr.core.satellite.Observer
import java.time.Instant
import kotlin.math.*

internal fun rad(d: Double) = Math.toRadians(d)

internal fun deg(r: Double) = Math.toDegrees(r)

fun wrapBearing(d: Double) = ((d % 360) + 360) % 360

fun signedBearing(d: Double) =
    wrapBearing(d + 180) - 180 // Opposite direction consistently goes left.

data class AzEl(val azimuth: Double, val elevation: Double) {
    init {
        require(azimuth.isFinite() && elevation.isFinite() && elevation in -90.0..90.0)
    }

    internal fun vector() =
        V(
            sin(rad(azimuth)) * cos(rad(elevation)),
            cos(rad(azimuth)) * cos(rad(elevation)),
            sin(rad(elevation)),
        )
}

internal data class V(val x: Double, val y: Double, val z: Double) {
    operator fun plus(v: V) = V(x + v.x, y + v.y, z + v.z)

    operator fun minus(v: V) = V(x - v.x, y - v.y, z - v.z)

    operator fun times(n: Double) = V(x * n, y * n, z * n)

    fun dot(v: V) = x * v.x + y * v.y + z * v.z

    fun cross(v: V) = V(y * v.z - z * v.y, z * v.x - x * v.z, x * v.y - y * v.x)

    fun unit(): V {
        val n = sqrt(dot(this))
        require(n > 1e-9 && n.isFinite())
        return this * (1 / n)
    }

    fun direction() = AzEl(wrapBearing(deg(atan2(x, y))), deg(asin(z.coerceIn(-1.0, 1.0))))
}

/**
 * Android row-major device → magnetic ENU. Device +Y is the NATURAL top edge, never
 * display-remapped.
 */
data class Rotation(val matrix: List<Double>) {
    internal fun apply(v: V) =
        V(
            matrix[0] * v.x + matrix[1] * v.y + matrix[2] * v.z,
            matrix[3] * v.x + matrix[4] * v.y + matrix[5] * v.z,
            matrix[6] * v.x + matrix[7] * v.y + matrix[8] * v.z,
        )

    internal fun column(i: Int) = V(matrix[i], matrix[i + 3], matrix[i + 6])

    fun checked(): Rotation {
        require(matrix.size == 9 && matrix.all(Double::isFinite))
        val a = column(0)
        val b = column(1)
        val c = column(2)
        require(listOf(a, b, c).all { abs(it.dot(it) - 1) < 0.02 })
        require(abs(a.dot(b)) < 0.02 && abs(a.dot(c)) < 0.02 && abs(b.dot(c)) < 0.02)
        require(abs(a.cross(b).dot(c) - 1) < 0.02)
        return this
    }
}

data class PointingCalibration(
    val schema: Int = 1,
    val headingDegrees: Double = 0.0,
    val pitchDegrees: Double = 0.0,
    val sourceId: String = "none",
    val sourceName: String = "Not calibrated",
    val timeUtc: String = "2000-01-01T00:00:00Z",
    val observer: Observer? = null,
    val deviceBinding: String = "",
) {
    init {
        require(schema == 1 && headingDegrees.isFinite() && headingDegrees in -180.0..180.0)
        require(pitchDegrees.isFinite() && pitchDegrees in -30.0..30.0)
        require(sourceId.length <= 128 && sourceName.length <= 160 && deviceBinding.length <= 128)
        Instant.parse(timeUtc)
        observer?.copy()
    }
}

data class PointingSettings(
    val calibration: PointingCalibration? = null,
    val thresholdDegrees: Double = 15.0,
    val haptics: Boolean = false,
) {
    init {
        require(thresholdDegrees.isFinite() && thresholdDegrees in 2.0..30.0)
        calibration?.copy()
    }
}

data class PointingResult(
    val boom: AzEl? = null,
    val rightDegrees: Double? = null,
    val upDegrees: Double? = null,
    val totalDegrees: Double? = null,
    val azimuthMeaningful: Boolean = false,
    val problem: String? = null,
) {
    val valid
        get() = problem == null && boom != null && totalDegrees != null
}

/**
 * Pitch about device +X FIRST (+pitch lifts +Y toward +Z), then magnetic→true/yaw about local +U.
 * Positive declination means magnetic north lies east of true north; az(true)=az(magnetic)+D.
 * Calibration heading is a constant local-vertical correction, not a magnetic interference model.
 */
internal fun trueBoom(
    rotation: Rotation,
    declinationDegrees: Double,
    calibration: PointingCalibration,
): V {
    rotation.checked()
    calibration.copy()
    require(declinationDegrees.isFinite() && abs(declinationDegrees) <= 180)
    val p = rad(calibration.pitchDegrees)
    val magnetic = rotation.apply(V(0.0, cos(p), sin(p))).unit()
    val yaw = rad(declinationDegrees + calibration.headingDegrees)
    return V(
            magnetic.x * cos(yaw) + magnetic.y * sin(yaw),
            -magnetic.x * sin(yaw) + magnetic.y * cos(yaw),
            magnetic.z,
        )
        .unit()
}

/**
 * Direction of the physical boom (device +Y after mount pitch), referenced to true north when
 * [declinationDegrees] is the local magnetic declination, or to magnetic north when it is 0.
 * Applies the declination and mount heading exactly once. Null for an invalid pose/calibration.
 */
fun boomDirection(
    rotation: Rotation,
    declinationDegrees: Double,
    calibration: PointingCalibration,
): AzEl? =
    try {
        trueBoom(rotation, declinationDegrees, calibration).direction()
    } catch (_: IllegalArgumentException) {
        null
    }

fun pointingError(
    rotation: Rotation,
    declinationDegrees: Double,
    calibration: PointingCalibration,
    target: AzEl,
): PointingResult =
    try {
        val trueBoom = trueBoom(rotation, declinationDegrees, calibration)
        val boom = trueBoom.direction()
        val total = deg(acos(trueBoom.dot(target.vector()).coerceIn(-1.0, 1.0)))
        PointingResult(
            boom,
            signedBearing(target.azimuth - boom.azimuth),
            target.elevation - boom.elevation,
            total,
            target.elevation < 80 && abs(boom.elevation) < 89.9,
        )
    } catch (_: IllegalArgumentException) {
        PointingResult(problem = "Invalid orientation or calibration")
    }

data class PointingPose(val rotation: Rotation, val timestampNanos: Long, val accuracy: Int) {
    /** Guidance may use fresh low-quality poses with a visible warning. */
    fun fresh(now: Long) =
        timestampNanos > 0 && now >= timestampNanos && now - timestampNanos <= 500_000_000L

    /** Calibration still requires at least medium reported compass accuracy. */
    fun usable(now: Long) = accuracy >= 2 && fresh(now)
}

data class Guidance(
    val valid: Boolean,
    val onTarget: Boolean,
    val zenith: Boolean,
    val right: Double?,
    val up: Double?,
    val total: Double?,
)

/** UI-owned hysteresis. Call even when sensor/target invalid to immediately clear green. */
class PointingGate {
    private var zenith = false
    private var onTarget = false

    fun update(
        result: PointingResult,
        target: AzEl?,
        usable: Boolean,
        threshold: Double,
    ): Guidance {
        require(threshold in 2.0..30.0)
        if (!usable || !result.valid || target == null) {
            onTarget = false
            return Guidance(false, false, zenith, null, null, null)
        }
        zenith = if (zenith) target.elevation > 77 else target.elevation >= 80
        val total = checkNotNull(result.totalDegrees)
        onTarget = if (onTarget) total <= threshold + 2 else total <= threshold
        return Guidance(
            true,
            onTarget,
            zenith,
            if (zenith || !result.azimuthMeaningful) null else result.rightDegrees,
            result.upDegrees,
            total,
        )
    }
}
