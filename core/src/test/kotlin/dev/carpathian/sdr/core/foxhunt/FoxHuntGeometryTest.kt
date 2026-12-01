package dev.carpathian.sdr.core.foxhunt

import kotlin.math.abs
import kotlin.random.Random
import org.junit.Assert.*
import org.junit.Test

class FoxHuntGeometryTest {
    private val fox = GeoPoint(51.5000, -0.1000)

    /** A station [eastM]/[northM] from the fox, with its exact true bearing to the fox. */
    private fun station(
        id: String,
        eastM: Double,
        northM: Double,
        errorDeg: Double = 0.0,
        positionSigmaM: Double = 5.0,
        sigmaDeg: Double = 8.0,
    ): StationBearing {
        val p = LocalTangentPlane(fox).toGeo(eastM, northM)
        val (bearing, _) = bearingAndDistance(p, fox)
        return StationBearing(id, p, positionSigmaM, wrap360(bearing + errorDeg), sigmaDeg)
    }

    private fun missM(result: FixResult): Double {
        assertTrue("expected estimate, got $result", result is FixResult.Estimate)
        return bearingAndDistance((result as FixResult.Estimate).position, fox).second
    }

    @Test
    fun twoGoodRaysLocateAnApproximateCandidate() {
        val r = FoxFix.solve(listOf(station("a", -800.0, -600.0), station("b", 700.0, -700.0)))
        assertTrue(missM(r) < 5.0)
        r as FixResult.Estimate
        assertTrue(r.approximate)
        assertEquals(36, r.outline.size)
        assertTrue(r.semiMajorM > 0)
    }

    @Test
    fun threeNoisyRaysContainTheFoxAndOneOfFourOutliersIsRejected() {
        val random = Random(3)
        val noisy =
            listOf(
                station("a", -900.0, -400.0, random.nextDouble(-3.0, 3.0)),
                station("b", 800.0, -600.0, random.nextDouble(-3.0, 3.0)),
                station("c", 100.0, 1000.0, random.nextDouble(-3.0, 3.0)),
            )
        val r = FoxFix.solve(noisy) as FixResult.Estimate
        assertFalse(r.approximate)
        val miss = missM(r)
        assertTrue("miss $miss vs ellipse ${r.semiMajorM}", miss < r.semiMajorM)
        val withOutlier = noisy + station("bad", -300.0, -1200.0, 40.0)
        val o = FoxFix.solve(withOutlier) as FixResult.Estimate
        assertEquals(listOf("bad"), o.rejected)
        assertTrue(missM(o) < 150)
    }

    @Test
    fun threeRaysWithOneOutlierAreAmbiguous() {
        val r =
            FoxFix.solve(
                listOf(
                    station("a", -900.0, -400.0),
                    station("b", 800.0, -600.0),
                    station("c", 100.0, -1000.0, 35.0),
                )
            )
        assertEquals(FixResult.Problem(FixProblem.AMBIGUOUS), r)
    }

    @Test
    fun sameSiteParallelAndBehindAreRejected() {
        assertEquals(
            FixProblem.SAME_SITE,
            (FoxFix.solve(listOf(station("a", 0.0, -1000.0), station("b", 5.0, -1000.0))) as FixResult.Problem).problem,
        )
        assertEquals(
            FixProblem.NEARLY_PARALLEL,
            (FoxFix.solve(listOf(station("a", 0.0, -1000.0), station("b", 150.0, -1000.0))) as FixResult.Problem).problem,
        )
        val behind =
            listOf(station("a", -800.0, -600.0, 180.0), station("b", 700.0, -700.0, 180.0))
        assertEquals(FixProblem.BEHIND, (FoxFix.solve(behind) as FixResult.Problem).problem)
        assertEquals(FixProblem.TOO_FEW, (FoxFix.solve(listOf(station("a", 1.0, 1.0))) as FixResult.Problem).problem)
    }

    @Test
    fun coarseLocationsCannotSeparateNearbyStations() {
        val r =
            FoxFix.solve(
                listOf(
                    station("a", -400.0, -300.0, positionSigmaM = 2000.0),
                    station("b", 300.0, -300.0, positionSigmaM = 2000.0),
                )
            )
        assertEquals(FixResult.Problem(FixProblem.SAME_SITE), r)
    }

    @Test
    fun northWrapBearingsSolve() {
        // Stations south-east and south-west see the fox at ~350° and ~10°.
        val a = station("a", 180.0, -1000.0)
        val b = station("b", -180.0, -1000.0)
        assertTrue(a.bearingDeg > 340 && b.bearingDeg < 20)
        assertTrue(missM(FoxFix.solve(listOf(a, b))) < 5.0)
    }

    @Test
    fun uncertaintyGrowsWithLocationAndBearingError() {
        fun area(positionSigma: Double, sigmaDeg: Double) =
            (FoxFix.solve(
                    listOf(
                        station("a", -900.0, -400.0, positionSigmaM = positionSigma, sigmaDeg = sigmaDeg),
                        station("b", 800.0, -600.0, positionSigmaM = positionSigma, sigmaDeg = sigmaDeg),
                        station("c", 100.0, 1000.0, positionSigmaM = positionSigma, sigmaDeg = sigmaDeg),
                    )
                ) as FixResult.Estimate)
                .let { it.semiMajorM * it.semiMinorM }
        assertTrue(area(100.0, 8.0) > area(5.0, 8.0))
        assertTrue(area(5.0, 16.0) > area(5.0, 8.0))
        // Spread between the bearings also widens the region.
        val spread =
            FoxFix.solve(
                listOf(
                    station("a", -900.0, -400.0, 6.0),
                    station("b", 800.0, -600.0, -6.0),
                    station("c", 100.0, 1000.0, 6.0),
                )
            ) as FixResult.Estimate
        assertTrue(spread.semiMajorM * spread.semiMinorM > area(5.0, 8.0))
    }

    @Test
    fun tangentPlaneRoundTripAndBearings() {
        val plane = LocalTangentPlane(GeoPoint(-33.9, 151.2))
        for (e in listOf(-30_000.0, 0.0, 12_345.0)) for (n in listOf(-20_000.0, 0.0, 30_000.0)) {
            val geo = plane.toGeo(e, n)
            val back = plane.toEnu(geo)
            assertEquals(e, back[0], 0.05)
            assertEquals(n, back[1], 0.05)
        }
        val (north, d) = bearingAndDistance(GeoPoint(0.0, 0.0), GeoPoint(0.01, 0.0))
        assertEquals(0.0, abs(angleDelta(0.0, north)), 1e-6)
        assertEquals(1105.7, d, 1.0)
        val (east, _) = bearingAndDistance(GeoPoint(0.0, 179.999), GeoPoint(0.0, -179.999))
        assertEquals(90.0, east, 1e-6)
        assertEquals(
            FixProblem.TOO_FAR,
            (FoxFix.solve(
                    listOf(
                        StationBearing("a", GeoPoint(50.0, 0.0), 5.0, 90.0, 8.0),
                        StationBearing("b", GeoPoint(51.5, 0.0), 5.0, 120.0, 8.0),
                    )
                ) as FixResult.Problem)
                .problem,
        )
    }
}
