package dev.carpathian.sdr.core.foxhunt

import dev.carpathian.sdr.core.DeviceControl
import dev.carpathian.sdr.core.GainCapabilities
import dev.carpathian.sdr.core.GainEffect
import org.junit.Assert.*
import org.junit.Test

class FoxHuntModelTest {
    private fun mark(
        id: String,
        trueNorth: Boolean = true,
        position: GeoPoint? = GeoPoint(51.0, 0.0),
        accuracy: Double? = 5.0,
        quality: HeadingQuality = HeadingQuality.GOOD,
        hunt: String = "h",
        hz: Long = 145_550_000,
    ) =
        FoxMark(
            id,
            hunt,
            hz,
            1_700_000_000_000,
            position,
            accuracy,
            false,
            45.0,
            trueNorth,
            quality,
            50.0,
            -60f,
            "Step 10",
            0,
        )

    @Test
    fun onlyPlacedTrueNorthMarksEnterTheFit() {
        assertNotNull(mark("a").station())
        assertNull(mark("b", trueNorth = false).station())
        assertNull(mark("c", position = null).station())
        assertNull(mark("d", accuracy = null).station())
        assertTrue(mark("e", quality = HeadingQuality.UNRELIABLE).bearingSigmaDeg() > mark("f").bearingSigmaDeg())
    }

    @Test
    fun twoPoorBearingsAskForAThird() {
        fun at(id: String, east: Double, quality: HeadingQuality): FoxMark {
            val fox = GeoPoint(51.0, 0.0)
            val p = LocalTangentPlane(fox).toGeo(east, -1000.0)
            return mark(id, position = p, quality = quality).copy(bearingDeg = bearingAndDistance(p, fox).first)
        }
        val good = FoxHunt("h", 145_550_000, 0, listOf(at("a", -800.0, HeadingQuality.GOOD), at("b", 800.0, HeadingQuality.LOW)))
        assertTrue(good.usableFix() is FixResult.Estimate)
        val poor = FoxHunt("h", 145_550_000, 0, listOf(at("a", -800.0, HeadingQuality.LOW), at("b", 800.0, HeadingQuality.LOW)))
        assertTrue(poor.fix() is FixResult.Estimate)
        assertEquals(FixProblem.TOO_FEW, (poor.usableFix() as FixResult.Problem).problem)
        assertEquals(
            FoxHint.MOVE_SIDEWAYS,
            foxHint(base.copy(sweep = snapshot(BeamResult.Beam(10.0, 40.0, 12f, false, false)), markCount = 2, fix = poor.usableFix())),
        )
    }

    @Test
    fun travelFollowsTheBearing() {
        val start = GeoPoint(45.0, 25.0)
        val end = travel(start, 123.0, 2_000.0)
        val (bearing, distance) = bearingAndDistance(start, end)
        assertEquals(123.0, bearing, 1e-3)
        assertEquals(2_000.0, distance, 0.5)
        assertEquals(LocalTangentPlane.MAX_EXTENT_M, bearingAndDistance(start, travel(start, 10.0, 1e9)).second, 50.0)
    }

    @Test(expected = IllegalArgumentException::class)
    fun huntsNeverCombineTargets() {
        FoxHunt("h", 145_550_000, 0, listOf(mark("a"), mark("b", hz = 145_500_000)))
    }

    private val base =
        FoxHintInputs(
            running = true,
            replay = false,
            haveLevel = true,
            settling = false,
            overload = OverloadState.NONE,
            compassAvailable = true,
            compassQuality = HeadingQuality.GOOD,
            trueNorth = true,
            sweep = null,
            markCount = 0,
            haveLocation = true,
            fix = null,
        )

    private fun snapshot(beam: BeamResult, coverage: Double = 0.9) =
        SweepSnapshot(emptyList(), -90f, -60f, coverage, coverage > 0.83, beam, 1, 20.0)

    @Test
    fun flatCompleteSweepAsksForLessGainOrFewerReflections() {
        fun sweep(lit: Int, complete: Boolean = true) =
            SweepSnapshot(
                List(72) { SectorState(true, if (it < lit) -40f else null) },
                -90f,
                -40f,
                1.0,
                complete,
                BeamResult.None(NoBeamReason.POOR_CONTRAST),
                1,
                20.0,
            )
        assertEquals(FoxHint.ALL_AROUND, foxHint(base.copy(sweep = sweep(72))))
        assertEquals(FoxHint.ALL_AROUND, foxHint(base.copy(sweep = sweep(58))))
        assertEquals(FoxHint.NO_CLEAR_DIRECTION, foxHint(base.copy(sweep = sweep(40))))
        assertEquals(FoxHint.NO_CLEAR_DIRECTION, foxHint(base.copy(sweep = sweep(72, complete = false))))
        // A blocking compass problem still comes first, as on the phone screenshot.
        assertEquals(
            FoxHint.COMPASS_UNRELIABLE,
            foxHint(base.copy(sweep = sweep(72), compassQuality = HeadingQuality.UNRELIABLE)),
        )
    }

    @Test
    fun hintsPrioritizeTheBlockingCondition() {
        assertEquals(FoxHint.START_RADIO, foxHint(base.copy(running = false)))
        assertEquals(FoxHint.GAIN_SETTLING, foxHint(base.copy(settling = true)))
        assertEquals(FoxHint.OVERLOADED, foxHint(base.copy(overload = OverloadState.POSSIBLE)))
        assertEquals(FoxHint.COMPASS_UNAVAILABLE, foxHint(base.copy(compassAvailable = false)))
        assertEquals(FoxHint.SWEEP, foxHint(base))
        assertEquals(
            FoxHint.KEEP_TURNING,
            foxHint(base.copy(sweep = snapshot(BeamResult.None(NoBeamReason.COVERAGE), 0.4))),
        )
        val beam = BeamResult.Beam(10.0, 40.0, 12f, false, false)
        assertEquals(FoxHint.HOLD_AND_MARK, foxHint(base.copy(sweep = snapshot(beam))))
        assertEquals(
            FoxHint.TWO_LOBES,
            foxHint(base.copy(sweep = snapshot(beam.copy(ambiguous = true)))),
        )
        assertEquals(FoxHint.MAGNETIC, foxHint(base.copy(sweep = snapshot(beam), trueNorth = false)))
        assertEquals(
            FoxHint.MOVE_SIDEWAYS,
            foxHint(
                base.copy(
                    sweep = snapshot(beam),
                    markCount = 2,
                    fix = FixResult.Problem(FixProblem.NEARLY_PARALLEL),
                )
            ),
        )
        assertEquals(
            FoxHint.NEED_LOCATION,
            foxHint(base.copy(sweep = snapshot(beam), markCount = 1, haveLocation = false)),
        )
    }

    private val rspLike =
        listOf(
            DeviceControl.IntegerDeviceControl("lna", "LNA state", 0..9, 3, "state", gainEffect = GainEffect.REDUCES),
            DeviceControl.IntegerDeviceControl("ifgr", "IF gain reduction", 20..59, 40, "dB", gainEffect = GainEffect.REDUCES),
            DeviceControl.IntegerDeviceControl("auto", "Auto IF gain", 0..1, 0, "", toggle = true, gainEffect = GainEffect.AUTOMATIC),
        )

    @Test
    fun indexedGainStepsDownAndFixesAuto() {
        val rtl = GainCapabilities.Indexed(29)
        assertEquals(GainStep.Indexed(9, "Step 10 → 9"), FoxGainStep.down(rtl, 10, emptyList(), emptyMap()))
        assertTrue(FoxGainStep.down(rtl, 0, emptyList(), emptyMap()) is GainStep.Unavailable)
        assertEquals(14, (FoxGainStep.down(rtl, null, emptyList(), emptyMap()) as GainStep.Indexed).index)
        assertTrue(FoxGainStep.down(GainCapabilities.Indexed(), null, emptyList(), emptyMap()) is GainStep.Unavailable)
    }

    @Test
    fun reductionControlsStepTowardLessGain() {
        val auto = FoxGainStep.down(null, null, rspLike, mapOf("lna" to 3, "ifgr" to 40, "auto" to 1))
        assertEquals(mapOf("lna" to 3, "ifgr" to 40, "auto" to 0), (auto as GainStep.Controls).values)
        val step = FoxGainStep.down(null, null, rspLike, mapOf("lna" to 3, "ifgr" to 40, "auto" to 0))
        assertEquals(46, (step as GainStep.Controls).values["ifgr"])
        val lna = FoxGainStep.down(null, null, rspLike, mapOf("lna" to 3, "ifgr" to 59, "auto" to 0))
        assertEquals(mapOf("lna" to 4, "ifgr" to 59, "auto" to 0), (lna as GainStep.Controls).values)
        assertTrue(
            FoxGainStep.down(null, null, rspLike, mapOf("lna" to 9, "ifgr" to 59, "auto" to 0)) is GainStep.Unavailable
        )
        val raises =
            listOf(DeviceControl.IntegerDeviceControl("g", "Gain", 0..49, 30, "dB", gainEffect = GainEffect.RAISES))
        assertEquals(24, (FoxGainStep.down(null, null, raises, mapOf("g" to 30)) as GainStep.Controls).values["g"])
    }
}
