package dev.carpathian.sdr.core.satellite.pointing

import dev.carpathian.sdr.core.satellite.SatellitePass
import java.time.Instant

enum class PointingPhase {
    BEFORE,
    DURING,
    ENDED,
}

data class PointingTarget(
    val phase: PointingPhase,
    val direction: AzEl?,
    val future: List<AzEl>,
    val aos: Instant?,
)

fun targetForPass(now: Instant, pass: SatellitePass, look: (Instant) -> AzEl): PointingTarget {
    val rise = pass.horizonRise
    val set = pass.horizonSet
    if (rise != null && now < rise)
        return PointingTarget(PointingPhase.BEFORE, look(rise), emptyList(), rise)
    if (set != null && now >= set)
        return PointingTarget(PointingPhase.ENDED, null, emptyList(), rise)
    return PointingTarget(
        PointingPhase.DURING,
        look(now),
        (1..3).map { now.plusSeconds(it * 10L) }.filter { set == null || it < set }.map(look),
        rise,
    )
}
