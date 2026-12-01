package dev.carpathian.sdr.core.foxhunt

import kotlin.math.ln
import kotlin.math.exp

/** One channel power measurement at its own measurement time (elapsed-realtime clock). */
data class LevelSample(val timeNanos: Long, val dbfs: Float)

/**
 * Change of the channel level over about two seconds: median of the newest half second minus the
 * median of the half second ending two seconds earlier. Unknown across gaps or without history.
 */
class LevelTrend(
    private val spanNanos: Long = 2_000_000_000L,
    private val windowNanos: Long = 500_000_000L,
    private val maxGapNanos: Long = 300_000_000L,
) {
    private val samples = ArrayDeque<LevelSample>()

    fun clear() = samples.clear()

    fun add(sample: LevelSample) {
        val last = samples.lastOrNull()
        if (last != null && sample.timeNanos <= last.timeNanos) return
        if (last != null && sample.timeNanos - last.timeNanos > maxGapNanos) samples.clear()
        samples.addLast(sample)
        while (sample.timeNanos - samples.first().timeNanos > spanNanos + windowNanos)
            samples.removeFirst()
    }

    /** Smoothed current level: median of the newest window. */
    fun current(): Float? = medianIn(newestTime() - windowNanos, newestTime())

    fun changeDb(): Float? {
        val now = newestTime()
        val first = samples.firstOrNull() ?: return null
        if (now - first.timeNanos < spanNanos) return null
        val recent = medianIn(now - windowNanos, now) ?: return null
        val earlier = medianIn(now - spanNanos - windowNanos, now - spanNanos) ?: return null
        return recent - earlier
    }

    private fun newestTime() = samples.lastOrNull()?.timeNanos ?: 0L

    private fun medianIn(from: Long, to: Long): Float? {
        val v = samples.filter { it.timeNanos in from..to }.map { it.dbfs }.sorted()
        return if (v.isEmpty()) null else v[v.size / 2]
    }
}

/**
 * Pitch for the search tone. The same smoothed level maps logarithmically into a bounded,
 * comfortable range; volume stays steady.
 */
object FoxTone {
    const val LOW_HZ = 300.0
    const val HIGH_HZ = 1500.0

    fun pitchHz(levelDbfs: Float, lowDbfs: Float, highDbfs: Float): Double {
        if (!levelDbfs.isFinite()) return LOW_HZ
        val span = (highDbfs - lowDbfs).coerceAtLeast(6f)
        val f = ((levelDbfs - lowDbfs) / span).coerceIn(0f, 1f).toDouble()
        return exp(ln(LOW_HZ) + f * (ln(HIGH_HZ) - ln(LOW_HZ)))
    }
}

enum class OverloadState {
    NONE,

    /** Sustained near-ceiling plateau without clipping evidence: label only as possible. */
    POSSIBLE,

    /** Backend reported clipping/overload for a sustained period. */
    CONFIRMED,
}

/**
 * Close-range overload heuristic with dwell and hysteresis. A flat weak carrier, AGC holding a
 * moderate level or missing samples never produce a positive state. When the backend supplies a
 * clipping fraction it decides; otherwise a sustained, flat, near-ceiling level is "possible".
 */
class OverloadDetector(
    private val ceilingDbfs: Float = -12f,
    private val releaseDbfs: Float = -16f,
    private val flatSpreadDb: Float = 1.5f,
    private val dwellNanos: Long = 2_000_000_000L,
    private val releaseNanos: Long = 1_000_000_000L,
    private val maxGapNanos: Long = 300_000_000L,
    private val clipFraction: Double = 0.01,
) {
    private val samples = ArrayDeque<LevelSample>()
    private val clips = ArrayDeque<Pair<Long, Double>>()
    var state = OverloadState.NONE
        private set

    private var lowSince = 0L

    fun reset() {
        samples.clear()
        clips.clear()
        state = OverloadState.NONE
        lowSince = 0L
    }

    /** Optional backend clipping fraction (0..1) for the same time base. */
    fun addClipping(timeNanos: Long, fraction: Double) {
        if (!fraction.isFinite() || clips.lastOrNull()?.let { timeNanos <= it.first } == true) return
        clips.addLast(timeNanos to fraction.coerceIn(0.0, 1.0))
        while (timeNanos - clips.first().first > dwellNanos) clips.removeFirst()
    }

    fun add(sample: LevelSample): OverloadState {
        val last = samples.lastOrNull()
        if (last != null && sample.timeNanos <= last.timeNanos) return state
        if (last != null && sample.timeNanos - last.timeNanos > maxGapNanos) {
            reset()
        }
        samples.addLast(sample)
        while (sample.timeNanos - samples.first().timeNanos > dwellNanos) samples.removeFirst()
        val covered = sample.timeNanos - samples.first().timeNanos >= dwellNanos * 9 / 10
        val sorted = samples.map { it.dbfs }.sorted()
        val median = sorted[sorted.size / 2]
        val spread = sorted[(sorted.size - 1) * 9 / 10] - sorted[(sorted.size - 1) / 10]
        // Stop using an old clipping window when the backend stops reporting clipping.
        while (clips.isNotEmpty() && sample.timeNanos - clips.first().first > dwellNanos) {
            clips.removeFirst()
        }
        val clipped =
            clips.isNotEmpty() &&
                kotlin.math.abs(sample.timeNanos - clips.last().first) <= maxGapNanos &&
                clips.last().first - clips.first().first >= dwellNanos * 9 / 10 &&
                clips.all { it.second >= clipFraction }
        if (clipped) {
            state = OverloadState.CONFIRMED
            lowSince = 0L
            return state
        }
        if (state == OverloadState.NONE) {
            if (covered && median >= ceilingDbfs && spread <= flatSpreadDb)
                state = OverloadState.POSSIBLE
        } else {
            if (sample.dbfs < releaseDbfs) {
                if (lowSince == 0L) lowSince = sample.timeNanos
                if (sample.timeNanos - lowSince >= releaseNanos) {
                    state = OverloadState.NONE
                    lowSince = 0L
                }
            } else lowSince = 0L
            if (state == OverloadState.CONFIRMED && clips.isEmpty()) state = OverloadState.POSSIBLE
        }
        return state
    }
}
