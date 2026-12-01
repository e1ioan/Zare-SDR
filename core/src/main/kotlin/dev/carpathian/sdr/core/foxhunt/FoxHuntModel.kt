package dev.carpathian.sdr.core.foxhunt

/**
 * One MARK: the direction the antenna pointed when pressed, where it was pressed, and the context
 * needed to judge it later. Marks of different hunts or target frequencies are never combined.
 */
data class FoxMark(
    val id: String,
    val huntId: String,
    val targetHz: Long,
    val utcMillis: Long,
    val position: GeoPoint?,
    val positionAccuracyM: Double?,
    val manualPosition: Boolean,
    val bearingDeg: Double,
    val trueNorth: Boolean,
    val headingQuality: HeadingQuality,
    val beamWidthDeg: Double?,
    val levelDbfs: Float?,
    val gainLabel: String,
    val offsetHz: Int,
) {
    init {
        require(id.isNotBlank() && huntId.isNotBlank() && targetHz > 0)
        require(bearingDeg.isFinite() && bearingDeg in 0.0..360.0)
        require(positionAccuracyM == null || (positionAccuracyM.isFinite() && positionAccuracyM >= 0))
        require(beamWidthDeg == null || beamWidthDeg.isFinite())
    }

    /** Geographic fit input, or null for magnetic-only or unplaced marks. */
    fun station(): StationBearing? {
        if (!trueNorth || position == null) return null
        val accuracy = positionAccuracyM ?: return null
        return StationBearing(id, position, accuracy, bearingDeg, bearingSigmaDeg())
    }

    /** Proposed 1-sigma bearing error for a handheld directional antenna; not field-tested. */
    fun bearingSigmaDeg(): Double {
        val base = maxOf(BASE_SIGMA_DEG, (beamWidthDeg ?: 0.0) / 4)
        return base *
            when (headingQuality) {
                HeadingQuality.GOOD -> 1.0
                HeadingQuality.LOW -> 1.5
                HeadingQuality.UNRELIABLE -> 2.5
            }
    }

    companion object {
        const val BASE_SIGMA_DEG = 8.0
        /** Position error assumed for a point the user placed on the map. */
        const val MANUAL_POSITION_SIGMA_M = 25.0
    }
}

data class FoxHunt(
    val id: String,
    val targetHz: Long,
    val createdUtcMillis: Long,
    val marks: List<FoxMark> = emptyList(),
) {
    init {
        require(id.isNotBlank() && targetHz > 0)
        require(marks.all { it.huntId == id && it.targetHz == targetHz })
    }

    fun fix(): FixResult = FoxFix.solve(marks.mapNotNull { it.station() })

    /**
     * The fix behind an arrow and distance. Two crossing bearings that are both of reduced compass
     * quality are not enough: the user is asked for a third from a different place.
     */
    fun usableFix(): FixResult {
        val fix = fix()
        if (fix is FixResult.Estimate && fix.used.size == 2) {
            val poor =
                fix.used.all { id ->
                    marks.firstOrNull { it.id == id }?.headingQuality != HeadingQuality.GOOD
                }
            if (poor) return FixResult.Problem(FixProblem.TOO_FEW, fix.rejected)
        }
        return fix
    }
}

/**
 * Everything that makes two sweeps comparable. Any change restarts the live sweep and discards an
 * incompatible ghost; saved marks are unaffected.
 */
data class FoxSweepContext(
    val targetHz: Long,
    val sourceId: Long,
    val gainKey: String,
    val bandwidthHz: Int,
    val offsetHz: Int,
    val measurement: String,
)

enum class FoxHint(val text: String) {
    START_RADIO("Start the radio to measure this frequency"),
    REPLAY("Replay shows the level only; marks need live reception"),
    WAITING_LEVEL("Waiting for the channel level"),
    GAIN_SETTLING("Gain changed — waiting for settled readings"),
    OVERLOADED("Possibly overloaded — step gain down"),
    COMPASS_UNAVAILABLE("No compass: level, tone and Sniffer still work"),
    COMPASS_UNRELIABLE("Compass unreliable — move the phone in a figure-8"),
    MAGNETIC("No location for declination: bearings are magnetic"),
    SWEEP("Turn slowly to sweep"),
    KEEP_TURNING("Keep turning to complete the circle"),
    NO_SIGNAL("No usable signal yet — keep sweeping or raise gain"),
    NO_CLEAR_DIRECTION("No clear direction — try New sweep"),
    ALL_AROUND("Same level all around — lower the gain or move clear of reflections"),
    TWO_LOBES("Two similar directions — check front and back"),
    HOLD_AND_MARK("Hold on the strongest direction and mark"),
    NEED_LOCATION("Waiting for location — or place your point on the map"),
    MOVE_SIDEWAYS("Move sideways for another bearing"),
    MOVE_FARTHER("Move farther from your last mark"),
    ANOTHER_MARK("Bearings disagree — take another mark elsewhere"),
    FOLLOW_ARROW("Follow the arrow to the estimate"),
}

data class FoxHintInputs(
    val running: Boolean,
    val replay: Boolean,
    val haveLevel: Boolean,
    val settling: Boolean,
    val overload: OverloadState,
    val compassAvailable: Boolean,
    val compassQuality: HeadingQuality?,
    val trueNorth: Boolean,
    val sweep: SweepSnapshot?,
    val markCount: Int,
    val haveLocation: Boolean,
    val fix: FixResult?,
    /**
     * Channel SNR from the existing spectrum estimate, when known. The sweep floor is learned
     * from the sweep itself, so a strong signal that is equal in every direction looks like "no
     * signal" to the ring; this tells the two apart.
     */
    val channelSnrDb: Float? = null,
)

/**
 * A complete sweep where nearly every visited direction is above the usable gate yet no lobe
 * stands out: typical very close to the transmitter, in strong reflections, with front-end
 * overload or with a non-directional antenna. Proposed threshold; not field-tested.
 */
fun SweepSnapshot.flatAllAround(litFraction: Double = FLAT_LIT_FRACTION): Boolean {
    if (!complete) return false
    val visited = sectors.count { it.visited }
    return visited > 0 && sectors.count { it.lit }.toDouble() / visited >= litFraction
}

const val FLAT_LIT_FRACTION = 0.8

/** Proposed: a channel this far above noise is a real signal even when the ring stays dark. */
const val STRONG_SNR_DB = 15f

/** One hint at a time, blocking conditions first. */
fun foxHint(i: FoxHintInputs): FoxHint {
    if (!i.running) return FoxHint.START_RADIO
    if (i.settling) return FoxHint.GAIN_SETTLING
    if (!i.haveLevel) return FoxHint.WAITING_LEVEL
    if (i.overload != OverloadState.NONE) return FoxHint.OVERLOADED
    if (i.replay) return FoxHint.REPLAY
    if (!i.compassAvailable) return FoxHint.COMPASS_UNAVAILABLE
    if (i.compassQuality == HeadingQuality.UNRELIABLE) return FoxHint.COMPASS_UNRELIABLE
    val sweep = i.sweep
    if (sweep == null || sweep.coverage < 0.1) return FoxHint.SWEEP
    val strong = (i.channelSnrDb ?: Float.NaN) >= STRONG_SNR_DB
    when (val beam = sweep.beam) {
        is BeamResult.None ->
            return when (beam.reason) {
                NoBeamReason.COVERAGE -> FoxHint.KEEP_TURNING
                NoBeamReason.NO_SIGNAL -> if (strong) FoxHint.ALL_AROUND else FoxHint.NO_SIGNAL
                NoBeamReason.UNREPEATED -> FoxHint.NO_CLEAR_DIRECTION
                NoBeamReason.POOR_CONTRAST ->
                    if (strong || sweep.flatAllAround()) FoxHint.ALL_AROUND
                    else FoxHint.NO_CLEAR_DIRECTION
            }
        is BeamResult.Beam -> if (beam.ambiguous) return FoxHint.TWO_LOBES
    }
    if (!i.trueNorth) return FoxHint.MAGNETIC
    if (i.markCount == 0) return FoxHint.HOLD_AND_MARK
    if (!i.haveLocation) return FoxHint.NEED_LOCATION
    return when (val fix = i.fix) {
        null -> FoxHint.MOVE_SIDEWAYS
        is FixResult.Estimate -> FoxHint.FOLLOW_ARROW
        is FixResult.Problem ->
            when (fix.problem) {
                FixProblem.TOO_FEW,
                FixProblem.NEARLY_PARALLEL -> FoxHint.MOVE_SIDEWAYS
                FixProblem.SAME_SITE -> FoxHint.MOVE_FARTHER
                FixProblem.BEHIND,
                FixProblem.INCONSISTENT,
                FixProblem.AMBIGUOUS,
                FixProblem.TOO_FAR -> FoxHint.ANOTHER_MARK
            }
    }
}
