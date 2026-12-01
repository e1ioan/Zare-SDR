package dev.carpathian.sdr.core.satellite

import java.time.Instant
import kotlin.math.*

data class SatellitePass(
    val catalogNumber: Int,
    /** Null means already visible at the beginning of the extended search. */
    val horizonRise: Instant?,
    /** Null means still visible at the end of the prediction horizon. */
    val horizonSet: Instant?,
    val maximum: LookAngle,
    val thresholdStart: Instant?,
    val thresholdEnd: Instant?,
    val ongoing: Boolean,
    val continuouslyVisible: Boolean,
) {
    val identity: String
        get() = "$catalogNumber:${horizonRise?.epochSecond?.div(60) ?: "continuous"}"
}

object PassPrediction {
    /**
     * Search at 10 s, refine crossings to <0.1 s and maxima to <0.1 s. Threshold is applied to each
     * complete horizon pass, never substituted for AOS/LOS.
     */
    fun predict(
        orbit: SatelliteOrbit,
        observer: Observer,
        now: Instant,
        hours: Int = 24,
        minimumElevation: Double = 10.0,
        cancelled: () -> Boolean = { false },
    ): List<SatellitePass> {
        require(hours in 1..168 && minimumElevation.isFinite() && minimumElevation in 0.0..89.0)
        val end = now.plusSeconds(hours * 3600L)
        val back = (86400 / orbit.elements.meanMotionRevDay * 1.2).toLong().coerceIn(600, 86400)
        val start = now.minusSeconds(back)
        fun elevation(t: Instant) = orbit.look(t, observer).elevationDeg
        fun crossing(a: Instant, b: Instant, target: Double): Instant {
            var lo = a
            var hi = b
            val above = elevation(lo) >= target
            while (java.time.Duration.between(lo, hi).toMillis() > 100) {
                val mid = lo.plusMillis(java.time.Duration.between(lo, hi).toMillis() / 2)
                if ((elevation(mid) >= target) == above) lo = mid else hi = mid
            }
            return lo.plusMillis(java.time.Duration.between(lo, hi).toMillis() / 2)
        }
        fun maximum(a: Instant, b: Instant): LookAngle {
            // Coarse maximum brackets multi-day/continuously visible arcs as well.
            var best = a
            var t = a
            while (t < b) {
                if (cancelled()) throw java.util.concurrent.CancellationException()
                if (elevation(t) > elevation(best)) best = t
                t = minOf(t.plusSeconds(60), b)
            }
            if (elevation(b) > elevation(best)) best = b
            var lo = maxOf(a, best.minusSeconds(60))
            var hi = minOf(b, best.plusSeconds(60))
            repeat(32) {
                val span = java.time.Duration.between(lo, hi).toNanos()
                val p = lo.plusNanos(span / 3)
                val q = hi.minusNanos(span / 3)
                if (elevation(p) < elevation(q)) lo = p else hi = q
            }
            return orbit.look(
                lo.plusNanos(java.time.Duration.between(lo, hi).toNanos() / 2),
                observer,
            )
        }
        val result = mutableListOf<SatellitePass>()
        var prior = start
        var priorEl = elevation(start)
        var rise: Instant? = null
        var visible = priorEl >= 0
        var arcStart = start
        fun finish(set: Instant?, limit: Instant) {
            if (limit <= now) return
            val peak = maximum(arcStart, limit)
            if (peak.elevationDeg < minimumElevation) return
            val thresholdStart =
                if (elevation(arcStart) >= minimumElevation) null
                else crossing(arcStart, peak.time, minimumElevation)
            val thresholdEnd =
                if (elevation(limit) >= minimumElevation) null
                else crossing(peak.time, limit, minimumElevation)
            result +=
                SatellitePass(
                    orbit.elements.catalogNumber,
                    rise,
                    set,
                    peak,
                    thresholdStart,
                    thresholdEnd,
                    arcStart <= now,
                    rise == null && set == null,
                )
        }
        while (prior < end) {
            if (cancelled()) throw java.util.concurrent.CancellationException()
            val next = minOf(prior.plusSeconds(10), end)
            val el = elevation(next)
            if (!visible && el >= 0) {
                rise = crossing(prior, next, 0.0)
                arcStart = rise!!
                visible = true
            } else if (visible && el < 0) {
                val set = crossing(prior, next, 0.0)
                finish(set, set)
                visible = false
                rise = null
            }
            prior = next
            priorEl = el
        }
        if (visible) finish(null, end)
        return result
    }
}

/** Pure scheduling guard. A late propagation result must present the same generation at apply. */
class TrackingGuard {
    private var generation = 0L
    private var active = false
    private var wall: Instant? = null
    private var mono = 0L

    @Synchronized
    fun arm(now: Instant, monotonicNanos: Long): Long {
        generation++
        active = true
        wall = now
        mono = monotonicNanos
        return generation
    }

    @Synchronized
    fun cancel(): Long {
        active = false
        return ++generation
    }

    @Synchronized fun current(token: Long) = active && generation == token

    @Synchronized
    fun clockValid(token: Long, now: Instant, monotonicNanos: Long): Boolean {
        if (!current(token)) return false
        val elapsed = (monotonicNanos - mono) / 1e9
        val utcElapsed = java.time.Duration.between(wall, now).toMillis() / 1000.0
        return abs(utcElapsed - elapsed) <= 5.0
    }
}
