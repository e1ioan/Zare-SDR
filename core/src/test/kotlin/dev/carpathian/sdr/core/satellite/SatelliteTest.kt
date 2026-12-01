package dev.carpathian.sdr.core.satellite

import com.google.gson.JsonParser
import java.time.Instant
import kotlin.math.abs
import kotlin.test.*

class SatelliteTest {
    private fun resource(name: String) = javaClass.getResource("/satellite/$name")!!.readText()

    private val fixture
        get() = JsonParser.parseString(resource("skyfield.json")).asJsonObject

    private fun orbit(): OrbitElements =
        fixture.let {
            OrbitImport.parse(
                    it["line1"].asString + "\n" + it["line2"].asString,
                    "Published fixture",
                    Instant.parse("2006-06-25T00:00:00Z"),
                )
                .single()
        }

    @Test
    fun publishedValladoNearEarthAndDeepSpaceVectors() {
        var count = 0
        var maxPosition = 0.0
        var maxVelocity = 0.0
        for (item in JsonParser.parseString(resource("vallado.json")).asJsonArray) {
            val f = item.asJsonObject
            val elements =
                OrbitImport.parse(
                        f["line1"].asString + "\n" + f["line2"].asString,
                        "Vallado verification",
                        Instant.parse("2026-11-12T00:00:00Z"),
                    )
                    .single()
            val orbit = SatelliteOrbit(elements)
            for (v in f["vectors"].asJsonArray) {
                val row = v.asJsonArray
                val t =
                    Instant.parse(elements.epochUtc).plusNanos((row[0].asDouble * 60e9).toLong())
                val actual = orbit.teme(t)
                for (i in 0..5) {
                    val error = abs(row[i + 1].asDouble * 1000 - actual[i])
                    if (i < 3) maxPosition = maxOf(maxPosition, error)
                    else maxVelocity = maxOf(maxVelocity, error)
                }
                for (i in 0..5) assertEquals(
                    row[i + 1].asDouble * 1000,
                    actual[i],
                    if (i < 3) 0.001 else 0.00001,
                    "cat=${elements.catalogNumber} minute=${row[0]} component=$i",
                )
                count++
            }
        }
        assertEquals(30, count)
        println("Vallado vectors=$count maxPositionM=$maxPosition maxVelocityMps=$maxVelocity")
    }

    @Test
    fun observerGeometryAndRangeRateAgainstSkyfield() {
        val orbit = SatelliteOrbit(orbit())
        val observer = Observer(41.1579, -8.6291, 100.0)
        for (item in fixture["look"].asJsonArray) {
            val f = item.asJsonObject
            val l = orbit.look(Instant.parse(f["time"].asString), observer)
            assertEquals(f["azimuth"].asDouble, l.azimuthDeg, 0.05)
            assertEquals(f["elevation"].asDouble, l.elevationDeg, 0.05)
            assertEquals(f["range"].asDouble, l.rangeKm, 2.0)
            assertEquals(f["rangeRate"].asDouble, l.rangeRateKmS, 0.002)
            val before = orbit.look(l.time.minusMillis(500), observer).rangeKm
            val after = orbit.look(l.time.plusMillis(500), observer).rangeKm
            assertEquals(after - before, l.rangeRateKmS, 0.001)
        }
    }

    @Test
    fun horizonPassesThresholdAndOngoingAgainstIndependentEvents() {
        val elements = orbit()
        val orbit = SatelliteOrbit(elements)
        val observer = Observer(41.1579, -8.6291, 100.0)
        val start = Instant.parse(fixture["start"].asString)
        val passes = PassPrediction.predict(orbit, observer, start, 24, 0.0)
        val expected = fixture["passes"].asJsonArray
        val complete = passes.filter { !it.ongoing && it.horizonSet != null }
        assertEquals(expected.size(), complete.size)
        complete.zip(expected).forEach { (actual, e) ->
            val f = e.asJsonObject
            assertTrue(
                abs(
                    java.time.Duration.between(
                            Instant.parse(f["rise"].asString),
                            actual.horizonRise,
                        )
                        .toMillis()
                ) < 2500
            )
            assertTrue(
                abs(
                    java.time.Duration.between(Instant.parse(f["set"].asString), actual.horizonSet)
                        .toMillis()
                ) < 2500
            )
            assertTrue(
                abs(
                    java.time.Duration.between(
                            Instant.parse(f["peak"].asString),
                            actual.maximum.time,
                        )
                        .toMillis()
                ) < 2500
            )
            assertEquals(f["elevation"].asDouble, actual.maximum.elevationDeg, 0.05)
        }
        val threshold = PassPrediction.predict(orbit, observer, start, 24, 30.0)
        assertTrue(threshold.isNotEmpty())
        threshold.forEach { p ->
            assertTrue(p.thresholdStart!! > p.horizonRise!!)
            assertTrue(p.thresholdEnd!! < p.horizonSet!!)
            assertEquals(30.0, orbit.look(p.thresholdStart!!, observer).elevationDeg, 0.02)
        }
        val p = threshold.first()
        val ongoing = PassPrediction.predict(orbit, observer, p.maximum.time, 1, 30.0).first()
        assertTrue(ongoing.ongoing)
        assertTrue(
            abs(java.time.Duration.between(p.horizonRise, ongoing.horizonRise).toMillis()) < 100
        )
        assertTrue(PassPrediction.predict(orbit, Observer(-90.0, 0.0), start, 24, 89.0).isEmpty())
    }

    @Test
    fun continuouslyVisibleGeosynchronousObjectIsNotInventedRiseSet() {
        val f = JsonParser.parseString(resource("geo.json")).asJsonObject
        val e =
            OrbitImport.parse(
                    f["line1"].asString + "\n" + f["line2"].asString,
                    "Vallado GEO",
                    Instant.EPOCH,
                )
                .single()
        val observer = Observer(f["observerLat"].asDouble, f["observerLon"].asDouble)
        val passes =
            PassPrediction.predict(SatelliteOrbit(e), observer, Instant.parse(e.epochUtc), 6, 10.0)
        assertEquals(1, passes.size)
        assertTrue(passes.single().continuouslyVisible)
        assertNull(passes.single().horizonRise)
        assertNull(passes.single().horizonSet)
    }

    @Test
    fun ommLargeIdentityAndTleValidation() {
        val json =
            """[{"NORAD_CAT_ID":123456789,"OBJECT_NAME":"large identity","EPOCH":"2026-11-12T00:00:00.000000","MEAN_MOTION":15.1,"ECCENTRICITY":0.001,"INCLINATION":51.6,"RA_OF_ASC_NODE":12.3,"ARG_OF_PERICENTER":40.0,"MEAN_ANOMALY":30.0,"BSTAR":0.0001}]"""
        val e = OrbitImport.parse(json, "test", Instant.EPOCH).single()
        assertEquals(123456789, e.catalogNumber)
        assertNotNull(SatelliteOrbit(e).look(Instant.parse(e.epochUtc), Observer(0.0, 0.0)))
        assertFails { OrbitImport.parse(json.replace("51.6", "999"), "test", Instant.EPOCH) }
        assertFails { OrbitImport.parse(json.replace("0.001", "1.1"), "test", Instant.EPOCH) }
        assertFails {
            OrbitImport.parse(json.replace("\"BSTAR\"", "\"MISSING\""), "test", Instant.EPOCH)
        }
        assertFails {
            OrbitImport.parse(
                fixture["line1"].asString.dropLast(1) + "0\n" + fixture["line2"].asString,
                "test",
                Instant.EPOCH,
            )
        }
        assertFails { OrbitImport.parse("broken", "test", Instant.EPOCH) }
        assertFails {
            OrbitImport.parse(" ".repeat(OrbitImport.MAX_BYTES + 1), "test", Instant.EPOCH)
        }
        assertFails { Observer(Double.NaN, 0.0) }
    }

    @Test
    fun dopplerSignMagnitudeCalibrationSeparationAndAge() {
        assertEquals(3404, ReceiveDoppler.deltaHz(145800000, -7.0))
        assertEquals(-10274, ReceiveDoppler.deltaHz(440000000, 7.0))
        assertEquals(0, ReceiveDoppler.deltaHz(145800000, 0.0))
        assertEquals(145803904, ReceiveDoppler.frequencyHz(145800000, -7.0, 500))
        // Repeating always starts from nominal; never accumulates and never applies PPM.
        repeat(100) { assertEquals(145803404, ReceiveDoppler.frequencyHz(145800000, -7.0)) }
        val e = orbit().copy(epochUtc = "2026-11-12T00:00:00Z")
        assertNull(e.tuningIssue(Instant.parse("2026-11-13T00:00:00Z")))
        assertNotNull(e.tuningIssue(Instant.parse("2026-11-20T00:00:00Z")))
        assertNotNull(e.tuningIssue(Instant.parse("2026-11-10T00:00:00Z")))
    }

    @Test
    fun generationClockJumpAndRaceRetirement() {
        val g = TrackingGuard()
        val now = Instant.parse("2026-11-12T00:00:00Z")
        val first = g.arm(now, 0)
        assertTrue(g.clockValid(first, now.plusSeconds(1), 1_000_000_000))
        assertFalse(g.clockValid(first, now.plusSeconds(100), 1_000_000_000))
        g.cancel()
        assertFalse(g.current(first))
        val second = g.arm(now, 0)
        assertTrue(second > first)
        assertFalse(g.current(first))
        assertTrue(g.clockValid(second, now.plusSeconds(7200), 7_200_000_000_000))
        val started = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        var applied = false
        val worker = Thread {
            started.countDown()
            release.await()
            if (g.current(second)) applied = true
        }
        worker.start()
        started.await()
        g.cancel()
        release.countDown()
        worker.join(1000)
        assertFalse(worker.isAlive)
        assertFalse(applied)
    }

    @Test
    fun datelineDoesNotJoinAcrossWorld() {
        fun p(lon: Double) = LookAngle(Instant.EPOCH, 0.0, 0.0, 1.0, 0.0, 0.0, lon)
        val split = SatelliteOrbit.splitDateline(listOf(p(179.0), p(-179.0), p(-178.0)))
        assertEquals(listOf(1, 2), split.map { it.size })
        assertEquals(emptyList(), SatelliteOrbit.splitDateline(emptyList()))
    }
}
