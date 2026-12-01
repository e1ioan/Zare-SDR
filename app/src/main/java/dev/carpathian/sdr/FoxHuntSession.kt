package dev.carpathian.sdr

import dev.carpathian.sdr.core.foxhunt.*

/**
 * Live sweep state for one visible fox-hunt workspace. It owns no radio, USB, FFT or decoder: it
 * only pairs published channel levels with headings recorded on the same monotonic clock.
 * All calls arrive on the main thread.
 */
internal class FoxHuntSession {
    val headings = HeadingHistory()
    private var sweep = SweepAccumulator()
    val trend = LevelTrend()
    val overload = OverloadDetector()
    var context: FoxSweepContext? = null
        private set
    var ghost: SweepSnapshot? = null
        private set
    var snapshot: SweepSnapshot? = null
        private set
    var lastLevelNanos = 0L
        private set
    var paired = 0
        private set
    /** Slowly relaxing envelope for the Sniffer bar and tone when no sweep scale exists yet. */
    var snifferLow = Float.NaN
        private set
    var snifferHigh = Float.NaN
        private set
    private var sweepSite: FoxFixSample? = null
    private var clockwise: SweepSnapshot? = null
    private var anticlockwise: SweepSnapshot? = null

    /** Restarts the sweep, the trend and the overload dwell; keeps comparable ghosts only. */
    fun use(next: FoxSweepContext) {
        if (next == context) return
        context = next
        ghost = null
        clockwise = null
        anticlockwise = null
        restart()
    }

    /** User-requested New sweep: the finished sweep becomes the ghost. */
    fun newSweep() {
        snapshot?.takeIf { it.coverage >= 0.5 }?.let { ghost = it }
        restart()
    }

    private fun restart() {
        sweep = SweepAccumulator()
        snapshot = null
        trend.clear()
        overload.reset()
        sweepSite = null
        lastLevelNanos = 0
        paired = 0
        snifferLow = Float.NaN
        snifferHigh = Float.NaN
    }

    fun heading(sample: HeadingSample) {
        val previous = headings.newest
        headings.add(sample)
        // A change between true and magnetic reference changes every bearing in the sweep.
        if (previous != null && previous.trueNorth != sample.trueNorth) {
            ghost = null
            restart()
        }
    }

    /**
     * Moving more than a few tens of metres mixes two observation points into one ring, so the
     * sweep restarts. Coarse fixes cannot tell and are ignored.
     */
    fun site(fix: FoxFixSample?) {
        if (fix == null || fix.accuracyM > MAX_SITE_ACCURACY_M) return
        val start = sweepSite ?: run { sweepSite = fix; return }
        val moved = bearingAndDistance(start.position, fix.position).second
        if (moved > maxOf(SITE_MOVE_M, 2 * (start.accuracyM + fix.accuracyM))) {
            newSweep()
            sweepSite = fix
        }
    }

    /** A measured level at [timeNanos] (elapsed-realtime timeline). Returns true when paired. */
    fun level(timeNanos: Long, dbfs: Float, pairing: Boolean): Boolean {
        if (!dbfs.isFinite()) return false
        val sample = LevelSample(timeNanos, dbfs)
        trend.add(sample)
        overload.add(sample)
        snifferLow = if (snifferLow.isNaN()) dbfs else minOf(dbfs, snifferLow + ENVELOPE_RELAX_DB)
        snifferHigh = if (snifferHigh.isNaN()) dbfs else maxOf(dbfs, snifferHigh - ENVELOPE_RELAX_DB)
        lastLevelNanos = timeNanos
        if (!pairing) return false
        val heading = headings.headingAt(timeNanos) ?: return false
        sweep.add(heading.azimuthDeg, dbfs, timeNanos)
        paired++
        return true
    }

    /** Recomputed at display rate, not per level, to keep the main thread light. */
    fun refresh(): SweepSnapshot? {
        if (paired == 0) {
            snapshot = null
            return null
        }
        val s = sweep.snapshot()
        snapshot = s
        if (s.complete && s.beam is BeamResult.Beam) {
            if (s.direction > 0) clockwise = s
            if (s.direction < 0) anticlockwise = s
        }
        return s
    }

    /** Pairing lag from a complete clockwise and anticlockwise sweep at this context, if any. */
    fun lagSeconds(): Double? {
        val cw = clockwise ?: return null
        val ccw = anticlockwise ?: return null
        val a = cw.beam as? BeamResult.Beam ?: return null
        val b = ccw.beam as? BeamResult.Beam ?: return null
        return estimatePairingLagSeconds(
            a.azimuthDeg,
            b.azimuthDeg,
            cw.meanRateDegPerSec ?: return null,
            ccw.meanRateDegPerSec ?: return null,
        )
    }

    fun hasLevel(nowNanos: Long) = lastLevelNanos > 0 && foxFresh(nowNanos - lastLevelNanos, LEVEL_FRESH_NANOS)

    companion object {
        /** Proposed: published VFO level latency (one-pole ~10 ms) plus delivery. Field-check. */
        const val LEVEL_LATENCY_NANOS = 15_000_000L
        const val LEVEL_FRESH_NANOS = 500_000_000L
        const val SITE_MOVE_M = 30.0
        const val MAX_SITE_ACCURACY_M = 25.0
        /** Per level sample (10–60/s): the envelope forgets a peak over tens of seconds. */
        const val ENVELOPE_RELAX_DB = 0.02f
    }
}
