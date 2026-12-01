package dev.carpathian.sdr.core.foxhunt

import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.pow

/** Compass quality as reported for the pose that supplied a heading. */
enum class HeadingQuality {
    GOOD,
    LOW,
    UNRELIABLE,
}

/**
 * One antenna heading at a sensor time. [trueNorth] is false when no declination was available;
 * such headings may be drawn (labelled magnetic) but never enter the geographic fit.
 */
data class HeadingSample(
    val timeNanos: Long,
    val azimuthDeg: Double,
    val trueNorth: Boolean,
    val quality: HeadingQuality,
) {
    init {
        require(azimuthDeg.isFinite())
    }
}

/**
 * Bounded pose history on the common monotonic (elapsed-realtime) clock. Levels are paired with
 * the heading at their own measurement time by interpolation between bracketing poses; a level
 * outside the retained span, across a sensor gap, or in the future is rejected, never repainted
 * with a newer heading.
 */
class HeadingHistory(
    private val spanNanos: Long = 3_000_000_000L,
    private val maxGapNanos: Long = 150_000_000L,
    private val holdNanos: Long = 30_000_000L,
    private val capacity: Int = 1024,
) {
    private val samples = ArrayDeque<HeadingSample>()

    val newest: HeadingSample?
        get() = samples.lastOrNull()

    fun clear() = samples.clear()

    fun add(sample: HeadingSample) {
        val last = samples.lastOrNull()
        if (last != null) {
            if (sample.timeNanos <= last.timeNanos) return
            if (sample.trueNorth != last.trueNorth) samples.clear()
        }
        samples.addLast(sample)
        while (
            samples.size > capacity ||
                (samples.size > 1 && sample.timeNanos - samples.first().timeNanos > spanNanos)
        ) samples.removeFirst()
    }

    fun headingAt(timeNanos: Long): HeadingSample? {
        if (samples.isEmpty()) return null
        val last = samples.last()
        if (timeNanos >= last.timeNanos)
            return if (timeNanos - last.timeNanos <= holdNanos) last.copy(timeNanos = timeNanos)
            else null
        if (timeNanos < samples.first().timeNanos) return null
        var hi = samples.size - 1
        var lo = 0
        while (hi - lo > 1) {
            val mid = (lo + hi) / 2
            if (samples[mid].timeNanos <= timeNanos) lo = mid else hi = mid
        }
        val a = samples[lo]
        val b = samples[hi]
        if (b.timeNanos - a.timeNanos > maxGapNanos) return null
        val f = (timeNanos - a.timeNanos).toDouble() / (b.timeNanos - a.timeNanos).toDouble()
        return HeadingSample(
            timeNanos,
            interpolateHeading(a.azimuthDeg, b.azimuthDeg, f),
            a.trueNorth,
            if (a.quality.ordinal >= b.quality.ordinal) a.quality else b.quality,
        )
    }
}

/** Display state of one ring sector. */
data class SectorState(val visited: Boolean, val levelDbfs: Float?) {
    /** Visited and above the usable-signal gate. */
    val lit
        get() = levelDbfs != null
}

sealed interface BeamResult {
    data class Beam(
        val azimuthDeg: Double,
        val widthDeg: Double,
        val contrastDb: Float,
        /** A second comparable lobe exists (front/back or reflection ambiguity). */
        val ambiguous: Boolean,
        val broad: Boolean,
    ) : BeamResult

    data class None(val reason: NoBeamReason) : BeamResult
}

enum class NoBeamReason {
    COVERAGE,
    NO_SIGNAL,
    UNREPEATED,
    POOR_CONTRAST,
}

/** Immutable copy for drawing; the ghost keeps the previous comparable sweep. */
data class SweepSnapshot(
    val sectors: List<SectorState>,
    val scaleLowDbfs: Float,
    val scaleHighDbfs: Float,
    val coverage: Double,
    val complete: Boolean,
    val beam: BeamResult,
    /** +1 clockwise, -1 anticlockwise, 0 undetermined. */
    val direction: Int,
    val meanRateDegPerSec: Double?,
) {
    fun brightness(index: Int): Float? {
        val level = sectors[index].levelDbfs ?: return null
        val span = scaleHighDbfs - scaleLowDbfs
        return if (span <= 0f) 1f else ((level - scaleLowDbfs) / span).coerceIn(0f, 1f)
    }
}

/**
 * Builds one sweep of north-referenced sectors from (heading, level) pairs. Each sector keeps a
 * short window and uses its median, so an isolated spike cannot light it. Observations below the
 * usable-signal gate mark a sector visited but unlit, so an intermittent transmitter leaves gaps.
 */
class SweepAccumulator(val sectorCount: Int = SECTORS, private val window: Int = 5) {
    private val values = List(sectorCount) { ArrayDeque<Float>() }
    private val visited = BooleanArray(sectorCount)
    private val floorWindow = ArrayDeque<Float>()
    private var lastAzimuth: Double? = null
    private var lastTimeNanos = 0L
    private var firstTimeNanos = 0L
    private var signedTurn = 0.0
    private var absoluteTurn = 0.0
    private var scaleHigh = Float.NEGATIVE_INFINITY

    val sectorWidth
        get() = 360.0 / sectorCount

    fun sectorOf(azimuthDeg: Double): Int =
        (floor(wrap360(azimuthDeg + sectorWidth / 2) / sectorWidth).toInt()) % sectorCount

    fun sectorCenter(index: Int): Double = index * sectorWidth

    fun add(azimuthDeg: Double, levelDbfs: Float, timeNanos: Long) {
        if (!azimuthDeg.isFinite() || !levelDbfs.isFinite()) return
        val sector = sectorOf(azimuthDeg)
        val q = values[sector]
        q.addLast(levelDbfs)
        while (q.size > window) q.removeFirst()
        visited[sector] = true
        floorWindow.addLast(levelDbfs)
        while (floorWindow.size > FLOOR_WINDOW) floorWindow.removeFirst()
        lastAzimuth?.let { previous ->
            val d = angleDelta(previous, azimuthDeg)
            // A jump larger than this between consecutive pairs is a pose glitch, not rotation.
            if (abs(d) < MAX_STEP_DEG) {
                signedTurn += d
                absoluteTurn += abs(d)
            }
        } ?: run { firstTimeNanos = timeNanos }
        lastAzimuth = azimuthDeg
        lastTimeNanos = timeNanos
    }

    private fun floorDbfs(): Float {
        if (floorWindow.isEmpty()) return Float.NaN
        val sorted = floorWindow.sorted()
        return sorted[((sorted.size - 1) * 0.1).toInt()]
    }

    private fun robust(q: ArrayDeque<Float>): Float? {
        if (q.size < 2) return null
        val sorted = q.sorted()
        return if (sorted.size == 2) sorted[0] else sorted[sorted.size / 2]
    }

    fun coverage(): Double = visited.count { it }.toDouble() / sectorCount

    fun snapshot(): SweepSnapshot {
        val floor = floorDbfs()
        val gate = floor + GATE_DB
        val states =
            List(sectorCount) { i ->
                val level = robust(values[i])
                SectorState(visited[i], level?.takeIf { floor.isFinite() && it >= gate })
            }
        val highest = states.mapNotNull { it.levelDbfs }.maxOrNull()
        if (highest != null && highest > scaleHigh) scaleHigh = highest
        val coverage = coverage()
        val seconds = (lastTimeNanos - firstTimeNanos) / 1e9
        return SweepSnapshot(
            states,
            if (floor.isFinite()) floor else -140f,
            if (scaleHigh.isFinite()) scaleHigh else (if (floor.isFinite()) floor else -140f),
            coverage,
            coverage >= COMPLETE_COVERAGE,
            beam(states, floor, coverage),
            when {
                signedTurn > DIRECTION_DEG -> 1
                signedTurn < -DIRECTION_DEG -> -1
                else -> 0
            },
            if (seconds > 0.5 && absoluteTurn > DIRECTION_DEG) absoluteTurn / seconds else null,
        )
    }

    private fun beam(states: List<SectorState>, floor: Float, coverage: Double): BeamResult {
        if (coverage < BEAM_COVERAGE) return BeamResult.None(NoBeamReason.COVERAGE)
        val lit = states.indices.filter { states[it].lit }
        if (lit.isEmpty() || !floor.isFinite()) return BeamResult.None(NoBeamReason.NO_SIGNAL)
        // The peak must be a sector measured repeatedly; thinly sampled sectors can join the lobe.
        val peak =
            lit.filter { values[it].size >= REPEAT_SAMPLES }.maxByOrNull { states[it].levelDbfs!! }
                ?: return BeamResult.None(NoBeamReason.UNREPEATED)
        val peakLevel = states[peak].levelDbfs!!
        val visitedLevels =
            states.indices
                .filter { states[it].visited }
                .map { states[it].levelDbfs ?: robust(values[it]) ?: floor }
                .sorted()
        val localFloor = visitedLevels[visitedLevels.size / 2]
        val contrast = peakLevel - localFloor
        if (contrast < MIN_CONTRAST_DB) return BeamResult.None(NoBeamReason.POOR_CONTRAST)
        val lobe = mutableListOf(peak)
        for (direction in listOf(-1, 1)) {
            var i = peak
            while (true) {
                i = (i + direction).mod(sectorCount)
                if (i == peak || i in lobe) break
                val level = states[i].levelDbfs ?: break
                if (level < peakLevel - LOBE_DB) break
                lobe.add(i)
            }
        }
        val center =
            circularMean(
                lobe.map(::sectorCenter),
                lobe.map { 10.0.pow((states[it].levelDbfs!! - peakLevel) / 10.0) },
            ) ?: sectorCenter(peak)
        val width = lobe.size * sectorWidth
        val separated = lobe.toSet()
        val ambiguous =
            lit.any { i ->
                if (i in separated) return@any false
                val level = states[i].levelDbfs!!
                val away = lobe.minOf { abs(angleDelta(sectorCenter(it), sectorCenter(i))) }
                val left = states[(i - 1).mod(sectorCount)].levelDbfs ?: Float.NEGATIVE_INFINITY
                val right = states[(i + 1).mod(sectorCount)].levelDbfs ?: Float.NEGATIVE_INFINITY
                away >= SECOND_LOBE_SEPARATION_DEG &&
                    level >= peakLevel - LOBE_DB &&
                    level >= left &&
                    level >= right &&
                    values[i].size >= 2
            }
        return BeamResult.Beam(center, width, contrast, ambiguous, width > BROAD_LOBE_DEG)
    }

    companion object {
        const val SECTORS = 72
        /** Proposed thresholds; none are field-tested yet. */
        const val GATE_DB = 3f
        const val MIN_CONTRAST_DB = 6f
        const val LOBE_DB = 3f
        const val BEAM_COVERAGE = 0.75
        const val COMPLETE_COVERAGE = 300.0 / 360.0
        const val REPEAT_SAMPLES = 3
        const val BROAD_LOBE_DEG = 60.0
        const val SECOND_LOBE_SEPARATION_DEG = 45.0
        private const val MAX_STEP_DEG = 45.0
        private const val DIRECTION_DEG = 30.0
        private const val FLOOR_WINDOW = 600
    }
}

/**
 * Pairing delay from two beams of the same station measured in opposite rotation directions.
 * A positive value means levels were paired with headings that were too new by that much.
 */
fun estimatePairingLagSeconds(
    clockwiseBeamDeg: Double,
    anticlockwiseBeamDeg: Double,
    clockwiseRateDegPerSec: Double,
    anticlockwiseRateDegPerSec: Double,
): Double? {
    val rates = abs(clockwiseRateDegPerSec) + abs(anticlockwiseRateDegPerSec)
    if (rates < 1.0) return null
    return angleDelta(anticlockwiseBeamDeg, clockwiseBeamDeg) / rates
}
