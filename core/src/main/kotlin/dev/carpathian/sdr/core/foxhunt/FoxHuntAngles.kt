package dev.carpathian.sdr.core.foxhunt

import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

/** Degrees in [0, 360). */
fun wrap360(degrees: Double): Double = ((degrees % 360.0) + 360.0) % 360.0

/** Signed shortest turn from [from] to [to], in (-180, 180]. */
fun angleDelta(from: Double, to: Double): Double {
    val d = wrap360(to - from)
    return if (d > 180.0) d - 360.0 else d
}

/** Weighted circular mean; null when the weights cancel (no defined direction). */
fun circularMean(degrees: List<Double>, weights: List<Double> = degrees.map { 1.0 }): Double? {
    require(degrees.size == weights.size)
    var x = 0.0
    var y = 0.0
    for (i in degrees.indices) {
        val r = Math.toRadians(degrees[i])
        x += weights[i] * cos(r)
        y += weights[i] * sin(r)
    }
    if (x * x + y * y < 1e-18) return null
    return wrap360(Math.toDegrees(atan2(y, x)))
}

/** Linear interpolation along the shortest arc between two headings. */
fun interpolateHeading(a: Double, b: Double, fraction: Double): Double =
    wrap360(a + angleDelta(a, b) * fraction)
