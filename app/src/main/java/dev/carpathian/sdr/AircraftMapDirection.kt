package dev.carpathian.sdr

import dev.carpathian.sdr.core.decoders.ReceivedKind
import dev.carpathian.sdr.core.decoders.ReceivedPosition
import dev.carpathian.sdr.core.decoders.ReceivedTarget
import kotlin.math.*

/** Ground track, not magnetic heading. Only positions from one uninterrupted source clock mix. */
internal fun aircraftMapBearing(target: ReceivedTarget): Double? {
    if (target.protocol != "adsb") return null
    val current = target.position ?: return null
    val rate = current.source.sampleRate
    val velocity = target.aircraft?.velocity
    if (
        velocity != null &&
            velocity.source == current.source &&
            abs(velocity.sample - current.sample) <= 60L * rate
    ) {
        val speed = velocity.value.groundSpeedKnots
        if (speed != null && speed.isFinite() && speed < 1.0) return null
        velocity.value.trackDegrees
            ?.takeIf { it.isFinite() && it in 0.0..360.0 }
            ?.let {
                return it % 360.0
            }
    }
    return trailBearing(target, current)
}

internal fun targetMapBearing(target: ReceivedTarget): Double? {
    if (target.kind == ReceivedKind.AIRCRAFT) return aircraftMapBearing(target)
    val current = target.position ?: return null
    return when (target.kind) {
        ReceivedKind.VESSEL,
        ReceivedKind.AUXILIARY_CRAFT,
        ReceivedKind.SAR_AIRCRAFT -> target.positionCourseDegrees ?: trailBearing(target, current)
        else -> null
    }
}

internal fun trailBearing(target: ReceivedTarget, current: ReceivedPosition): Double? {
    val rate = current.source.sampleRate
    val previous =
        target.trail.asReversed().firstOrNull {
            it.source == current.source &&
                it.sample < current.sample &&
                current.sample - it.sample <= 120L * rate &&
                positionDistanceMetres(it, current) >= 15.0
        } ?: return null
    return positionBearing(previous, current)
}

internal fun positionDistanceMetres(a: ReceivedPosition, b: ReceivedPosition): Double {
    val p1 = Math.toRadians(a.latitude)
    val p2 = Math.toRadians(b.latitude)
    val d =
        sin((p2 - p1) / 2).pow(2) +
            cos(p1) * cos(p2) * sin(Math.toRadians(b.longitude - a.longitude) / 2).pow(2)
    return 12_742_000 * asin(sqrt(d.coerceIn(0.0, 1.0)))
}

internal fun positionBearing(a: ReceivedPosition, b: ReceivedPosition): Double {
    val p1 = Math.toRadians(a.latitude)
    val p2 = Math.toRadians(b.latitude)
    val lon = Math.toRadians(b.longitude - a.longitude)
    return (Math.toDegrees(
        atan2(sin(lon) * cos(p2), cos(p1) * sin(p2) - sin(p1) * cos(p2) * cos(lon))
    ) + 360) % 360
}
