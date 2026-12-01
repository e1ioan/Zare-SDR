package dev.carpathian.sdr.core.foxhunt

import kotlin.math.abs
import kotlin.math.cos
import kotlin.random.Random
import org.junit.Assert.*
import org.junit.Test

/** Synthetic handheld sweeps: a directional pattern, uneven rotation and delayed level delivery. */
class FoxHuntSweepTest {
    private val nanos = 1_000_000L

    /** Yagi-like pattern: 0 dB on the boom, about −30 dB behind; 3 dB beamwidth ≈ 52°. */
    private fun yagiDb(offAxisDeg: Double) =
        maxOf(-30.0, -30.0 * (1 - cos(Math.toRadians(offAxisDeg))))

    private class Run(val snapshot: SweepSnapshot)

    /**
     * Rotates from [startDeg] through [turnDeg] (negative = anticlockwise) with an uneven rate,
     * optionally pausing. Levels are measured every 50 ms and delivered [deliveryLagMs] later;
     * the pairing looks the heading up at measurement time + [pairingErrorMs].
     */
    private fun sweep(
        foxDeg: Double = 358.0,
        startDeg: Double = 200.0,
        turnDeg: Double = 380.0,
        seconds: Double = 20.0,
        deliveryLagMs: Long = 150,
        pairingErrorMs: Long = 0,
        pauseAtFraction: Double? = null,
        pattern: (Double) -> Double = ::yagiDb,
        signalDbfs: Double = -60.0,
        noiseDbfs: Double = -95.0,
        spikeAtMs: Long? = null,
        seed: Int = 7,
    ): Run {
        val random = Random(seed)
        val history = HeadingHistory()
        val sweep = SweepAccumulator()
        val pending = ArrayDeque<LevelSample>()
        val totalMs = (seconds * 1000).toLong()
        val pauseMs = 2000L
        fun azimuthAt(ms: Long): Double {
            var t = ms.toDouble()
            pauseAtFraction?.let { f ->
                val at = totalMs * f
                if (t > at) t = if (t < at + pauseMs) at else t - pauseMs
            }
            val x = (t / (totalMs - if (pauseAtFraction != null) pauseMs else 0)).coerceIn(0.0, 1.0)
            // Uneven but monotonic rotation: fast and slow phases.
            val warped = x + 0.08 * kotlin.math.sin(2 * Math.PI * 3 * x) / (2 * Math.PI * 3)
            return wrap360(startDeg + turnDeg * warped)
        }
        var ms = 0L
        while (ms <= totalMs + deliveryLagMs) {
            history.add(HeadingSample(ms * nanos, azimuthAt(ms), true, HeadingQuality.GOOD))
            if (ms % 50 == 0L && ms <= totalMs) {
                val off = angleDelta(azimuthAt(ms), foxDeg)
                val signal = signalDbfs + pattern(off)
                val power =
                    10 * kotlin.math.log10(
                        Math.pow(10.0, signal / 10) + Math.pow(10.0, noiseDbfs / 10)
                    ) + random.nextDouble(-0.5, 0.5)
                val level = if (spikeAtMs == ms) power + 40 else power
                pending.addLast(LevelSample(ms * nanos, level.toFloat()))
            }
            while (pending.isNotEmpty() && pending.first().timeNanos + deliveryLagMs * nanos <= ms * nanos) {
                val sample = pending.removeFirst()
                val heading = history.headingAt(sample.timeNanos + pairingErrorMs * nanos)
                if (heading != null) sweep.add(heading.azimuthDeg, sample.dbfs, sample.timeNanos)
            }
            ms += 20
        }
        return Run(sweep.snapshot())
    }

    private fun assertBeamNear(snapshot: SweepSnapshot, expected: Double, toleranceDeg: Double) {
        val beam = snapshot.beam
        assertTrue("expected a beam, got $beam", beam is BeamResult.Beam)
        beam as BeamResult.Beam
        assertTrue(
            "beam ${beam.azimuthDeg} not within $toleranceDeg of $expected",
            abs(angleDelta(expected, beam.azimuthDeg)) <= toleranceDeg,
        )
        assertFalse(beam.ambiguous)
    }

    @Test
    fun clockwiseAndAnticlockwiseFindTheLobeAt358WithinOneSector() {
        val cw = sweep(turnDeg = 380.0).snapshot
        assertTrue(cw.complete)
        assertEquals(1, cw.direction)
        assertBeamNear(cw, 358.0, 5.0)
        val ccw = sweep(startDeg = 160.0, turnDeg = -380.0).snapshot
        assertEquals(-1, ccw.direction)
        assertBeamNear(ccw, 358.0, 5.0)
    }

    @Test
    fun beamIsStableAcrossNoiseSeedsAndBearings() {
        for (seed in 1..20) for (fox in listOf(0.0, 2.5, 177.0, 358.0)) {
            assertBeamNear(sweep(foxDeg = fox, seed = seed).snapshot, fox, 5.0)
            assertBeamNear(sweep(foxDeg = fox, startDeg = 160.0, turnDeg = -380.0, seed = seed).snapshot, fox, 5.0)
            assertTrue(sweep(pattern = { 0.0 }, seed = seed).snapshot.beam is BeamResult.None)
            assertTrue(sweep(signalDbfs = -200.0, spikeAtMs = 7000, seed = seed).snapshot.beam is BeamResult.None)
        }
    }

    @Test
    fun delayedDeliveryUnevenRotationAndPauseKeepTheBeam() {
        assertBeamNear(sweep(deliveryLagMs = 400).snapshot, 358.0, 5.0)
        assertBeamNear(sweep(pauseAtFraction = 0.4).snapshot, 358.0, 5.0)
        assertBeamNear(sweep(pauseAtFraction = 0.4, turnDeg = -380.0, startDeg = 160.0).snapshot, 358.0, 5.0)
    }

    @Test
    fun incompleteArcGivesNoBeam() {
        val run = sweep(startDeg = 300.0, turnDeg = 150.0, seconds = 8.0).snapshot
        assertFalse(run.complete)
        assertEquals(BeamResult.None(NoBeamReason.COVERAGE), run.beam)
        assertTrue(run.sectors.any { !it.visited })
    }

    @Test
    fun silenceOmnidirectionalAndSingleSpikeGiveNoConfidentBeam() {
        val silence = sweep(signalDbfs = -200.0).snapshot
        assertTrue(silence.beam is BeamResult.None)
        val omni = sweep(pattern = { 0.0 }).snapshot
        assertTrue("omni gave ${omni.beam}", omni.beam is BeamResult.None)
        val spike = sweep(signalDbfs = -200.0, spikeAtMs = 7000).snapshot
        assertTrue("spike gave ${spike.beam}", spike.beam is BeamResult.None)
    }

    @Test
    fun strongOmnidirectionalSweepIsFlatAllAround() {
        // Equal in every direction: the learned floor is the signal itself, so the ring stays
        // dark. Only the channel SNR shows it is strong, not absent.
        val omni = sweep(pattern = { 0.0 }, signalDbfs = -37.0).snapshot
        assertEquals(BeamResult.None(NoBeamReason.NO_SIGNAL), omni.beam)
        val inputs =
            FoxHintInputs(true, false, true, false, OverloadState.NONE, true, HeadingQuality.GOOD, true, omni, 0, true, null)
        assertEquals(FoxHint.NO_SIGNAL, foxHint(inputs))
        assertEquals(FoxHint.NO_SIGNAL, foxHint(inputs.copy(channelSnrDb = 5f)))
        assertEquals(FoxHint.ALL_AROUND, foxHint(inputs.copy(channelSnrDb = 55f)))
        // A few dB of ripple all round (like the phone screenshot): poor contrast, not a beam.
        val ripple = sweep(pattern = { off -> -4.0 * kotlin.math.abs(kotlin.math.sin(Math.toRadians(off * 3))) }, signalDbfs = -37.0).snapshot
        assertEquals(BeamResult.None(NoBeamReason.POOR_CONTRAST), ripple.beam)
        assertEquals(FoxHint.NO_CLEAR_DIRECTION, foxHint(inputs.copy(sweep = ripple)))
        assertEquals(FoxHint.ALL_AROUND, foxHint(inputs.copy(sweep = ripple, channelSnrDb = 55f)))
        // A real directional sweep keeps its beam whatever the SNR.
        val yagi = sweep().snapshot
        assertFalse(yagi.flatAllAround())
        assertEquals(FoxHint.HOLD_AND_MARK, foxHint(inputs.copy(sweep = yagi, channelSnrDb = 55f)))
    }

    @Test
    fun equalFrontAndBackLobesAreFlagged() {
        val frontBack: (Double) -> Double = { off -> maxOf(yagiDb(off), yagiDb(off + 180)) }
        val beam = sweep(pattern = frontBack).snapshot.beam
        assertTrue(beam is BeamResult.Beam && beam.ambiguous)
    }

    @Test
    fun broadLobeReportsAWideSector() {
        val broad: (Double) -> Double = { off -> maxOf(-30.0, -8.0 * (1 - cos(Math.toRadians(off)))) }
        val beam = sweep(pattern = broad).snapshot.beam
        assertTrue(beam is BeamResult.Beam && beam.broad && beam.widthDeg > 60)
    }

    @Test
    fun intermittentCarrierLeavesUnlitGaps() {
        val history = HeadingHistory()
        val sweep = SweepAccumulator()
        for (ms in 0L..18_000L step 20) {
            val az = wrap360(ms * 0.02)
            history.add(HeadingSample(ms * nanos, az, true, HeadingQuality.GOOD))
            if (ms % 50 == 0L) {
                val on = (ms / 3000) % 2 == 0L
                sweep.add(az, if (on) -60f else -95f, ms * nanos)
            }
        }
        val s = sweep.snapshot()
        assertTrue(s.sectors.count { it.visited && !it.lit } > 10)
        assertTrue(s.sectors.count { it.lit } > 10)
    }

    @Test
    fun pairingLagIsMeasuredFromOppositeSweeps() {
        // Pair each level with a heading 200 ms too new: the two directions disagree by 2ωτ.
        val cw = sweep(pairingErrorMs = 200, deliveryLagMs = 300).snapshot
        val ccw = sweep(startDeg = 160.0, turnDeg = -380.0, pairingErrorMs = 200, deliveryLagMs = 300).snapshot
        val a = cw.beam as? BeamResult.Beam ?: error("cw ${cw.beam} cov ${cw.coverage}")
        val b = ccw.beam as? BeamResult.Beam ?: error("ccw ${ccw.beam} cov ${ccw.coverage}")
        val lag =
            estimatePairingLagSeconds(a.azimuthDeg, b.azimuthDeg, cw.meanRateDegPerSec!!, ccw.meanRateDegPerSec!!)!!
        assertEquals(0.2, lag, 0.08)
    }

    @Test
    fun headingHistoryInterpolatesAcrossNorthAndRejectsStaleOrFuturePairs() {
        val h = HeadingHistory(spanNanos = 1_000 * nanos, maxGapNanos = 100 * nanos, holdNanos = 20 * nanos)
        h.add(HeadingSample(100 * nanos, 359.0, true, HeadingQuality.GOOD))
        h.add(HeadingSample(120 * nanos, 1.0, true, HeadingQuality.LOW))
        val mid = h.headingAt(110 * nanos)!!
        assertEquals(0.0, abs(angleDelta(0.0, mid.azimuthDeg)), 1e-9)
        assertEquals(HeadingQuality.LOW, mid.quality)
        assertNull("before history", h.headingAt(50 * nanos))
        assertNotNull("within hold", h.headingAt(135 * nanos))
        assertNull("future beyond hold", h.headingAt(200 * nanos))
        h.add(HeadingSample(400 * nanos, 90.0, true, HeadingQuality.GOOD))
        assertNull("across a sensor gap", h.headingAt(300 * nanos))
        h.add(HeadingSample(2_000 * nanos, 90.0, true, HeadingQuality.GOOD))
        assertNull("evicted beyond span", h.headingAt(110 * nanos))
        h.add(HeadingSample(1_990 * nanos, 10.0, true, HeadingQuality.GOOD))
        assertEquals("out-of-order ignored", 2_000 * nanos, h.newest!!.timeNanos)
        h.add(HeadingSample(2_010 * nanos, 91.0, false, HeadingQuality.GOOD))
        assertNull("reference change clears history", h.headingAt(2_000 * nanos))
    }

    @Test
    fun sectorsAreCenteredOnTheirAzimuth() {
        val s = SweepAccumulator()
        assertEquals(0, s.sectorOf(359.0))
        assertEquals(0, s.sectorOf(2.4))
        assertEquals(1, s.sectorOf(2.6))
        assertEquals(71, s.sectorOf(357.4))
    }
}
