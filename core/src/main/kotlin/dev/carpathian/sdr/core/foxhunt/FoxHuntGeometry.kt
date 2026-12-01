package dev.carpathian.sdr.core.foxhunt

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

data class GeoPoint(val latitude: Double, val longitude: Double) {
    init {
        require(latitude.isFinite() && latitude in -90.0..90.0)
        require(longitude.isFinite() && longitude in -180.0..180.0)
    }
}

/** One marked bearing: true-north direction from an observation point, with 1-sigma errors. */
data class StationBearing(
    val id: String,
    val position: GeoPoint,
    val positionSigmaM: Double,
    val bearingDeg: Double,
    val bearingSigmaDeg: Double,
) {
    init {
        require(positionSigmaM.isFinite() && positionSigmaM >= 0)
        require(bearingDeg.isFinite() && bearingSigmaDeg.isFinite() && bearingSigmaDeg > 0)
    }
}

enum class FixProblem {
    TOO_FEW,
    SAME_SITE,
    NEARLY_PARALLEL,
    BEHIND,
    INCONSISTENT,
    AMBIGUOUS,
    TOO_FAR,
}

sealed interface FixResult {
    data class Estimate(
        val position: GeoPoint,
        val semiMajorM: Double,
        val semiMinorM: Double,
        /** True bearing of the ellipse major axis. */
        val majorAxisDeg: Double,
        val used: List<String>,
        val rejected: List<String>,
        /** Two bearings only: a geometric area, not a statistical confidence region. */
        val approximate: Boolean,
        val outline: List<GeoPoint>,
    ) : FixResult

    data class Problem(val problem: FixProblem, val rejected: List<String> = emptyList()) :
        FixResult
}

/**
 * Local east/north/up tangent plane on the WGS-84 ellipsoid. Exact transforms through ECEF; the
 * bearing-line model is planar, so solutions are limited to [MAX_EXTENT_M] around the origin.
 */
class LocalTangentPlane(val origin: GeoPoint) {
    private val o = ecef(origin.latitude, origin.longitude)
    private val lat = Math.toRadians(origin.latitude)
    private val lon = Math.toRadians(origin.longitude)

    fun toEnu(p: GeoPoint): DoubleArray {
        val e = ecef(p.latitude, p.longitude)
        val dx = e[0] - o[0]
        val dy = e[1] - o[1]
        val dz = e[2] - o[2]
        val east = -sin(lon) * dx + cos(lon) * dy
        val north = -sin(lat) * cos(lon) * dx - sin(lat) * sin(lon) * dy + cos(lat) * dz
        return doubleArrayOf(east, north)
    }

    /** Surface point whose east/north coordinates equal ([east], [north]). */
    fun toGeo(east: Double, north: Double): GeoPoint {
        var e = east
        var n = north
        var geo = surface(e, n)
        repeat(4) {
            val back = toEnu(geo)
            e += east - back[0]
            n += north - back[1]
            geo = surface(e, n)
        }
        return geo
    }

    private fun surface(east: Double, north: Double): GeoPoint {
        // Point on the tangent plane, projected back onto the ellipsoid along its normal.
        val x = o[0] - sin(lon) * east - sin(lat) * cos(lon) * north
        val y = o[1] + cos(lon) * east - sin(lat) * sin(lon) * north
        val z = o[2] + cos(lat) * north
        val p = hypot(x, y)
        var phi = atan2(z, p * (1 - E2))
        repeat(6) {
            val n = A / sqrt(1 - E2 * sin(phi) * sin(phi))
            phi = atan2(z + E2 * n * sin(phi), p)
        }
        return GeoPoint(Math.toDegrees(phi), wrapLongitude(Math.toDegrees(atan2(y, x))))
    }

    companion object {
        const val MAX_EXTENT_M = 50_000.0
        private const val A = 6378137.0
        private const val F = 1 / 298.257223563
        private const val E2 = F * (2 - F)

        private fun ecef(latDeg: Double, lonDeg: Double): DoubleArray {
            val phi = Math.toRadians(latDeg)
            val lam = Math.toRadians(lonDeg)
            val n = A / sqrt(1 - E2 * sin(phi) * sin(phi))
            return doubleArrayOf(
                n * cos(phi) * cos(lam),
                n * cos(phi) * sin(lam),
                n * (1 - E2) * sin(phi),
            )
        }

        private fun wrapLongitude(d: Double) = ((d + 540.0) % 360.0) - 180.0
    }
}

/** True bearing and distance from [from] to [to] (planar about [from]; valid to ~50 km). */
/** Point [distanceM] from [from] along true bearing [bearingDeg]; distance is capped at the plane extent. */
fun travel(from: GeoPoint, bearingDeg: Double, distanceM: Double): GeoPoint {
    val d = distanceM.coerceIn(0.0, LocalTangentPlane.MAX_EXTENT_M)
    val t = Math.toRadians(bearingDeg)
    return LocalTangentPlane(from).toGeo(d * sin(t), d * cos(t))
}

fun bearingAndDistance(from: GeoPoint, to: GeoPoint): Pair<Double, Double> {
    val enu = LocalTangentPlane(from).toEnu(to)
    return wrap360(Math.toDegrees(atan2(enu[0], enu[1]))) to hypot(enu[0], enu[1])
}

/**
 * Bearing-only position fix. Two well-separated bearings that cross in front of both stations
 * give an approximate candidate; three or more are solved together by iteratively reweighted
 * least squares on perpendicular distance, weighting each ray by its angular error at range plus
 * its position error, with outlier rejection. Ambiguous or degenerate geometry is reported rather
 * than forced.
 */
object FoxFix {
    /** Proposed thresholds; none are field-tested yet. */
    const val MIN_CROSSING_DEG = 20.0
    const val SAME_SITE_M = 30.0
    const val OUTLIER_SIGMA = 3.0
    private const val CONFIDENCE_K = 2.45 // ~95% for a 2-D Gaussian

    private class Ray(val b: StationBearing, val p: DoubleArray) {
        val t = Math.toRadians(b.bearingDeg)
        val d = doubleArrayOf(sin(t), cos(t))
        val n = doubleArrayOf(cos(t), -sin(t))
    }

    private class Solution(
        val x: DoubleArray,
        val cov: DoubleArray,
        val residuals: DoubleArray,
        val forward: BooleanArray,
        val chi2: Double,
    )

    fun solve(bearings: List<StationBearing>): FixResult {
        if (bearings.size < 2) return FixResult.Problem(FixProblem.TOO_FEW)
        val origin =
            GeoPoint(
                bearings.map { it.position.latitude }.average(),
                bearings.map { it.position.longitude }.average(),
            )
        val plane = LocalTangentPlane(origin)
        val rays = bearings.map { Ray(it, plane.toEnu(it.position)) }
        if (rays.any { hypot(it.p[0], it.p[1]) > LocalTangentPlane.MAX_EXTENT_M })
            return FixResult.Problem(FixProblem.TOO_FAR)
        val separated = mutableListOf<Pair<Int, Int>>()
        for (i in rays.indices) for (j in i + 1 until rays.size) {
            val threshold =
                max(SAME_SITE_M, 2 * max(rays[i].b.positionSigmaM, rays[j].b.positionSigmaM))
            if (distance(rays[i].p, rays[j].p) > threshold) separated.add(i to j)
        }
        if (separated.isEmpty()) return FixResult.Problem(FixProblem.SAME_SITE)
        val crossing = separated.filter { (i, j) -> crosses(rays[i], rays[j]) }
        if (crossing.isEmpty())
            return FixResult.Problem(
                if (separated.all { (i, j) -> nearlyParallel(rays[i], rays[j]) })
                    FixProblem.NEARLY_PARALLEL
                else FixProblem.BEHIND
            )
        var active = rays.indices.toMutableList()
        val rejected = mutableListOf<Int>()
        var solution = fit(rays, active) ?: return FixResult.Problem(FixProblem.NEARLY_PARALLEL)
        while (true) {
            if (active.size == 2) {
                if (!solution.forward.all { it })
                    return FixResult.Problem(FixProblem.BEHIND, rejected.map { rays[it].b.id })
                break
            }
            // Judge each ray against the fit of the others, so one bad ray cannot hide by
            // pulling the joint solution toward itself.
            val misses = active.indices.map { k -> leaveOneOutMiss(rays, active, k) }
            val bad = misses.indices.maxBy { misses[it] }
            if (misses[bad] <= OUTLIER_SIGMA && solution.forward.all { it }) break
            if (active.size == 3 && ambiguous(rays, active))
                return FixResult.Problem(FixProblem.AMBIGUOUS, rejected.map { rays[it].b.id })
            rejected.add(active[bad])
            active = active.filterIndexed { k, _ -> k != bad }.toMutableList()
            solution = fit(rays, active) ?: return FixResult.Problem(FixProblem.NEARLY_PARALLEL)
        }
        if (active.size == 2 && !crosses(rays[active[0]], rays[active[1]]))
            return FixResult.Problem(FixProblem.NEARLY_PARALLEL, rejected.map { rays[it].b.id })
        val scale = if (active.size > 2) max(1.0, solution.chi2 / (active.size - 2)) else 1.0
        val a = solution.cov[0] * scale
        val b = solution.cov[1] * scale
        val c = solution.cov[3] * scale
        val mean = (a + c) / 2
        val diff = sqrt(((a - c) / 2) * ((a - c) / 2) + b * b)
        val major = CONFIDENCE_K * sqrt(max(mean + diff, 0.0))
        val minor = CONFIDENCE_K * sqrt(max(mean - diff, 0.0))
        // Eigenvector angle measured from east toward north; convert to a bearing from north.
        val angleFromEast = 0.5 * atan2(2 * b, a - c)
        val axisBearing = wrap360(90.0 - Math.toDegrees(angleFromEast)) % 180.0
        val outline =
            (0 until 36).map { k ->
                val u = 2 * Math.PI * k / 36
                val e = major * cos(u)
                val n = minor * sin(u)
                plane.toGeo(
                    solution.x[0] + e * cos(angleFromEast) - n * sin(angleFromEast),
                    solution.x[1] + e * sin(angleFromEast) + n * cos(angleFromEast),
                )
            }
        return FixResult.Estimate(
            plane.toGeo(solution.x[0], solution.x[1]),
            major,
            minor,
            axisBearing,
            active.map { rays[it].b.id },
            rejected.map { rays[it].b.id },
            active.size == 2,
            outline,
        )
    }

    private fun distance(a: DoubleArray, b: DoubleArray) = hypot(a[0] - b[0], a[1] - b[1])

    private fun nearlyParallel(a: Ray, b: Ray): Boolean {
        val angle = abs(angleDelta(a.b.bearingDeg, b.b.bearingDeg)) % 180.0
        return angle < MIN_CROSSING_DEG || angle > 180.0 - MIN_CROSSING_DEG
    }

    /** Lines cross at a usable angle, in front of both stations. */
    private fun crosses(a: Ray, b: Ray): Boolean {
        if (nearlyParallel(a, b)) return false
        val x = intersect(a, b) ?: return false
        return dot(a.d, minus(x, a.p)) > 0 && dot(b.d, minus(x, b.p)) > 0
    }

    private fun intersect(a: Ray, b: Ray): DoubleArray? {
        val det = a.d[0] * (-b.d[1]) - a.d[1] * (-b.d[0])
        if (abs(det) < 1e-9) return null
        val rx = b.p[0] - a.p[0]
        val ry = b.p[1] - a.p[1]
        val s = (rx * (-b.d[1]) - ry * (-b.d[0])) / det
        return doubleArrayOf(a.p[0] + s * a.d[0], a.p[1] + s * a.d[1])
    }

    private fun fit(rays: List<Ray>, active: List<Int>): Solution? {
        var x: DoubleArray? = null
        search@ for (i in active.indices) for (j in i + 1 until active.size) {
            if (crosses(rays[active[i]], rays[active[j]])) {
                x = intersect(rays[active[i]], rays[active[j]])
                break@search
            }
        }
        var estimate = x ?: return null
        var weights = DoubleArray(active.size)
        repeat(6) {
            weights =
                DoubleArray(active.size) { k ->
                    val r = rays[active[k]]
                    val range = max(distance(estimate, r.p), 1.0)
                    val angular = range * Math.toRadians(r.b.bearingSigmaDeg)
                    1.0 / (angular * angular + r.b.positionSigmaM * r.b.positionSigmaM + 1.0)
                }
            var m00 = 0.0
            var m01 = 0.0
            var m11 = 0.0
            var v0 = 0.0
            var v1 = 0.0
            for (k in active.indices) {
                val r = rays[active[k]]
                val w = weights[k]
                val c = dot(r.n, r.p)
                m00 += w * r.n[0] * r.n[0]
                m01 += w * r.n[0] * r.n[1]
                m11 += w * r.n[1] * r.n[1]
                v0 += w * r.n[0] * c
                v1 += w * r.n[1] * c
            }
            val det = m00 * m11 - m01 * m01
            if (det <= 1e-24 * max(1.0, m00 * m11)) return null
            estimate = doubleArrayOf((m11 * v0 - m01 * v1) / det, (m00 * v1 - m01 * v0) / det)
        }
        var m00 = 0.0
        var m01 = 0.0
        var m11 = 0.0
        val residuals = DoubleArray(active.size)
        val forward = BooleanArray(active.size)
        var chi2 = 0.0
        for (k in active.indices) {
            val r = rays[active[k]]
            val w = weights[k]
            m00 += w * r.n[0] * r.n[0]
            m01 += w * r.n[0] * r.n[1]
            m11 += w * r.n[1] * r.n[1]
            val perpendicular = dot(r.n, minus(estimate, r.p))
            residuals[k] = perpendicular * sqrt(w)
            chi2 += residuals[k] * residuals[k]
            forward[k] = dot(r.d, minus(estimate, r.p)) > 0
        }
        val det = m00 * m11 - m01 * m01
        if (det <= 0) return null
        val cov = doubleArrayOf(m11 / det, -m01 / det, -m01 / det, m00 / det)
        return Solution(estimate, cov, residuals, forward, chi2)
    }

    /** Normalized miss of ray [k] against the fit of the other active rays. */
    private fun leaveOneOutMiss(rays: List<Ray>, active: List<Int>, k: Int): Double {
        val others = active.filterIndexed { i, _ -> i != k }
        val s = fit(rays, others) ?: return 0.0
        val r = rays[active[k]]
        val offset = minus(s.x, r.p)
        val range = max(hypot(offset[0], offset[1]), 1.0)
        val sigma = hypot(range * Math.toRadians(r.b.bearingSigmaDeg), r.b.positionSigmaM)
        val miss = abs(dot(r.n, offset)) / sigma
        // A ray pointing away from where the others agree is inconsistent however close its line.
        return if (dot(r.d, offset) <= 0) miss + 1_000.0 else miss
    }

    /** With three rays, decides whether more than one pair is a plausible fix. */
    private fun ambiguous(rays: List<Ray>, active: List<Int>): Boolean {
        val consistent =
            active.indices.mapNotNull { drop ->
                val pair = active.filterIndexed { k, _ -> k != drop }
                if (!crosses(rays[pair[0]], rays[pair[1]])) return@mapNotNull null
                val s = fit(rays, pair) ?: return@mapNotNull null
                val third = rays[active[drop]]
                val miss = abs(dot(third.n, minus(s.x, third.p)))
                val range = max(distance(s.x, third.p), 1.0)
                val sigma =
                    hypot(range * Math.toRadians(third.b.bearingSigmaDeg), third.b.positionSigmaM)
                s to (miss / sigma)
            }
        // Two forward crossings that each disagree with their third ray: any one of the three
        // could be the bad bearing, so the observations cannot pick a candidate. When only one
        // pair crosses ahead of both stations, geometry identifies the outlier.
        return consistent.count { it.second > OUTLIER_SIGMA } >= 2
    }

    private fun dot(a: DoubleArray, b: DoubleArray) = a[0] * b[0] + a[1] * b[1]

    private fun minus(a: DoubleArray, b: DoubleArray) = doubleArrayOf(a[0] - b[0], a[1] - b[1])
}
