package dev.carpathian.sdr.core.foxhunt

import dev.carpathian.sdr.core.satellite.pointing.*
import kotlin.math.abs
import org.junit.Assert.*
import org.junit.Test

/** The fox hunt reuses the antenna-pointing boom math; declination applies exactly once. */
class FoxHuntHeadingTest {
    @Test
    fun boomDirectionAppliesDeclinationAndMountHeadingOnce() {
        for (az in listOf(0.0, 90.0, 181.0, 359.0)) {
            val r = poseRotation(az, 5.0, 30.0)
            val magnetic = boomDirection(r, 0.0, PointingCalibration())!!
            assertEquals(0.0, abs(angleDelta(az, magnetic.azimuth)), 1e-6)
            val trueNorth = boomDirection(r, 3.5, PointingCalibration())!!
            assertEquals(0.0, abs(angleDelta(az + 3.5, trueNorth.azimuth)), 1e-6)
            val mounted = boomDirection(r, 3.5, PointingCalibration(headingDegrees = -2.0))!!
            assertEquals(0.0, abs(angleDelta(az + 1.5, mounted.azimuth)), 1e-6)
        }
        assertNull(boomDirection(Rotation(List(9) { 0.0 }), 0.0, PointingCalibration()))
    }
}
