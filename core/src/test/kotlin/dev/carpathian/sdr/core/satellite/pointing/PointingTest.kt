package dev.carpathian.sdr.core.satellite.pointing

import dev.carpathian.sdr.core.satellite.Observer
import kotlin.math.*
import org.junit.Assert.*
import org.junit.Test

internal fun poseRotation(az: Double, el: Double, roll: Double = 0.0): Rotation {
    val y = AzEl(az, el).vector()
    val x0 = V(cos(rad(az)), -sin(rad(az)), 0.0)
    val z0 = x0.cross(y)
    val x = x0 * cos(rad(roll)) + z0 * sin(rad(roll))
    val z = z0 * cos(rad(roll)) - x0 * sin(rad(roll))
    return Rotation(listOf(x.x, y.x, z.x, x.y, y.y, z.y, x.z, y.z, z.z))
}

class PointingTest {
    @Test
    fun quadrantsElevationsRollAndPhysicalBoom() {
        for (az in listOf(0.0, 45.0, 90.0, 135.0, 180.0, 225.0, 270.0, 359.0)) for (el in
            listOf(-30.0, 0.0, 30.0, 70.0)) for (roll in listOf(-90.0, 0.0, 45.0, 90.0)) {
            val r =
                pointingError(poseRotation(az, el, roll), 0.0, PointingCalibration(), AzEl(az, el))
            assertTrue(r.valid)
            assertEquals(0.0, r.totalDegrees!!, 1e-5)
        }
    }

    @Test
    fun northWrapSignsAndOppositeTie() {
        fun error(a: Double, b: Double) =
            pointingError(poseRotation(a, 10.0), 0.0, PointingCalibration(), AzEl(b, 15.0))
        assertEquals(1.0, error(359.0, 0.0).rightDegrees!!, 1e-9)
        assertEquals(-1.0, error(0.0, 359.0).rightDegrees!!, 1e-9)
        assertEquals(5.0, error(0.0, 0.0).upDegrees!!, 1e-9)
        assertEquals(-180.0, error(0.0, 180.0).rightDegrees!!, 1e-9)
    }

    @Test
    fun declinationAndPitchThenHeadingOrder() {
        for ((az, d) in listOf(350.0 to 10.0, 10.0 to -10.0)) assertEquals(
            0.0,
            pointingError(poseRotation(az, 0.0), d, PointingCalibration(), AzEl(0.0, 0.0))
                .totalDegrees!!,
            1e-6,
        )
        val r =
            pointingError(
                poseRotation(0.0, 0.0, 90.0),
                5.0,
                PointingCalibration(headingDegrees = 15.0, pitchDegrees = 10.0),
                AzEl(10.0, 0.0),
            )
        assertEquals(0.0, r.totalDegrees!!, 1e-6)
        val lift =
            pointingError(
                poseRotation(0.0, 0.0),
                0.0,
                PointingCalibration(pitchDegrees = 10.0),
                AzEl(0.0, 15.0),
            )
        assertEquals(5.0, lift.upDegrees!!, 1e-6)
    }

    @Test
    fun zenithUsesFullVectorErrorAndHysteresis() {
        val gate = PointingGate()
        fun result(el: Double) =
            pointingError(poseRotation(0.0, 80.0), 0.0, PointingCalibration(), AzEl(180.0, el))
        val r = result(80.0)
        assertEquals(20.0, r.totalDegrees!!, 1e-6)
        val first = gate.update(r, AzEl(180.0, 80.0), true, 15.0)
        assertTrue(first.zenith)
        assertNull(first.right)
        assertFalse(first.onTarget)
        assertTrue(gate.update(result(79.0), AzEl(180.0, 79.0), true, 15.0).zenith)
        assertFalse(gate.update(result(76.0), AzEl(180.0, 76.0), true, 15.0).zenith)
    }

    @Test
    fun targetHysteresisAndStalePoseNeverGreen() {
        val gate = PointingGate()
        fun r(d: Double) =
            pointingError(poseRotation(0.0, 0.0), 0.0, PointingCalibration(), AzEl(d, 0.0))
        assertTrue(gate.update(r(14.0), AzEl(14.0, 0.0), true, 15.0).onTarget)
        assertTrue(gate.update(r(16.0), AzEl(16.0, 0.0), true, 15.0).onTarget)
        assertFalse(gate.update(r(18.0), AzEl(18.0, 0.0), true, 15.0).onTarget)
        assertFalse(gate.update(r(0.0), AzEl(0.0, 0.0), false, 15.0).valid)
        val p = PointingPose(poseRotation(0.0, 0.0), 1_000_000_000, 3)
        assertTrue(p.usable(1_400_000_000))
        assertFalse(p.usable(1_600_000_000))
        assertFalse(p.copy(accuracy = 1).usable(1_100_000_000))
    }

    @Test
    fun lowAccuracyGuidesButCannotCalibrateAndStaleNeverGuides() {
        val target = AzEl(20.0, 10.0)
        for (accuracy in -1..3) {
            val pose = PointingPose(poseRotation(0.0, 0.0), 1_000_000_000, accuracy)
            val result = pointingError(pose.rotation, 0.0, PointingCalibration(), target)
            assertTrue(PointingGate().update(result, target, pose.fresh(1_100_000_000), 15.0).valid)
            assertEquals(accuracy >= 2, pose.usable(1_100_000_000))
            assertFalse(
                PointingGate().update(result, target, pose.fresh(1_600_000_000), 15.0).valid
            )
            assertFalse(pose.fresh(999_999_999))
        }
    }

    @Test
    fun invalidRotationAndNumbersRejected() {
        assertFalse(
            pointingError(Rotation(List(9) { 0.0 }), 0.0, PointingCalibration(), AzEl(0.0, 0.0))
                .valid
        )
        assertFalse(
            pointingError(poseRotation(0.0, 0.0), Double.NaN, PointingCalibration(), AzEl(0.0, 0.0))
                .valid
        )
        assertTrue(runCatching { AzEl(Double.NaN, 0.0) }.isFailure)
    }

    @Test
    fun calibrationCircularAverageAndFailures() {
        fun samples(angles: List<Double>, roll: Double = 0.0) =
            angles.mapIndexed { i, a ->
                PointingPose(poseRotation(a, 30.0, roll), 1_000_000_000L + i * 50_000_000L, 3)
            }
        val steady = samples(List(31) { if (it % 2 == 0) 359.8 else 0.2 })
        val result =
            PointingCalibrationSolver.measure(
                steady,
                2_500_000_000,
                0.0,
                CalibrationReference(10.0, 30.0),
                false,
            )
        assertNull(result.problem)
        assertEquals(10.0, result.heading, 0.02)
        val moving = samples(List(31) { if (it % 2 == 0) 355.0 else 5.0 })
        assertNotNull(
            PointingCalibrationSolver.measure(
                    moving,
                    2_500_000_000,
                    0.0,
                    CalibrationReference(10.0, 30.0),
                    false,
                )
                .problem
        )
        assertNotNull(
            PointingCalibrationSolver.measure(
                    steady,
                    4_000_000_000,
                    0.0,
                    CalibrationReference(10.0, 30.0),
                    false,
                )
                .problem
        )
        assertNotNull(
            PointingCalibrationSolver.measure(
                    steady.map { it.copy(accuracy = 1) },
                    2_500_000_000,
                    0.0,
                    CalibrationReference(10.0, 30.0),
                    false,
                )
                .problem
        )
    }

    @Test
    fun calibrationPitchAndLandmarkUnknownElevation() {
        val s =
            List(31) {
                PointingPose(poseRotation(20.0, 25.0), 1_000_000_000L + it * 50_000_000L, 3)
            }
        val result =
            PointingCalibrationSolver.measure(
                s,
                2_500_000_000,
                0.0,
                CalibrationReference(30.0, 30.0),
                true,
            )
        assertNull(result.problem)
        assertEquals(10.0, result.heading, 1e-6)
        assertEquals(5.0, result.pitch, 1e-6)
        val landmark =
            PointingCalibrationSolver.measure(
                s,
                2_500_000_000,
                0.0,
                CalibrationReference(30.0, null),
                false,
                4.0,
            )
        assertNull(landmark.problem)
        assertEquals(4.0, landmark.pitch, 0.0)
        assertNotNull(
            PointingCalibrationSolver.measure(
                    s,
                    2_500_000_000,
                    0.0,
                    CalibrationReference(30.0, null),
                    true,
                )
                .problem
        )
        val tilted = s.map { it.copy(rotation = poseRotation(20.0, 25.0, 20.0)) }
        assertNotNull(
            PointingCalibrationSolver.measure(
                    tilted,
                    2_500_000_000,
                    0.0,
                    CalibrationReference(30.0, 30.0),
                    true,
                )
                .problem
        )
    }

    @Test
    fun geodesicLandmarkAndDistanceRejection() {
        val p = landmarkDirection(Observer(0.0, 0.0), 0.0, 1.0)
        assertEquals(90.0, p.azimuth, 1e-8)
        assertEquals(111319.490793, p.distanceM, 0.01)
        assertTrue(runCatching { landmarkDirection(Observer(0.0, 0.0), 0.0, 0.0) }.isFailure)
        assertTrue(runCatching { landmarkDirection(Observer(0.0, 0.0), 0.0, 180.0) }.isFailure)
    }

    @Test
    fun pitchCalibrationAcrossHeadingsElevationsAndRoll() {
        for (az in listOf(1.0, 100.0, 200.0, 359.0)) for (el in
            listOf(15.0, 35.0, 60.0)) for (roll in listOf(-8.0, 0.0, 8.0)) {
            val rotation = poseRotation(az, el, roll)
            val actual = PointingCalibration(headingDegrees = 12.0, pitchDegrees = 5.0)
            val target = trueBoom(rotation, -7.0, actual).direction()
            val samples = List(31) { PointingPose(rotation, 1_000_000_000L + it * 50_000_000L, 3) }
            val measured =
                PointingCalibrationSolver.measure(
                    samples,
                    2_500_000_000,
                    -7.0,
                    CalibrationReference(target.azimuth, target.elevation),
                    true,
                )
            assertNull("az=$az el=$el roll=$roll", measured.problem)
            assertEquals(actual.headingDegrees, measured.heading, 1e-7)
            assertEquals(actual.pitchDegrees, measured.pitch, 1e-7)
        }
        val rolled =
            List(31) {
                PointingPose(poseRotation(130.0, 65.0, 12.0), 1_000_000_000L + it * 50_000_000L, 3)
            }
        assertNotNull(
            PointingCalibrationSolver.measure(
                    rolled,
                    2_500_000_000,
                    0.0,
                    CalibrationReference(130.0, 65.0),
                    true,
                )
                .problem
        )
    }
}
