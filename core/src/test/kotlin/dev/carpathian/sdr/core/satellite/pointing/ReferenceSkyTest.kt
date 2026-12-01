package dev.carpathian.sdr.core.satellite.pointing

import dev.carpathian.sdr.core.satellite.Observer
import java.time.Instant
import kotlin.math.*
import org.junit.Assert.*
import org.junit.Test

class ReferenceSkyTest {
    @Test
    fun independentAstropyErfaAirlessTopocentricReferences() {
        val lines =
            checkNotNull(javaClass.getResourceAsStream("/satellite/pointing/sky-astropy.csv"))
                .bufferedReader()
                .readLines()
                .drop(1)
        var max = 0.0
        var horizonMoons = 0
        for (line in lines) {
            val c = line.split(',')
            val expected = AzEl(c[5].toDouble(), c[6].toDouble())
            val r =
                ReferenceSky.position(
                        c[0],
                        Instant.parse(c[1]),
                        Observer(c[2].toDouble(), c[3].toDouble(), c[4].toDouble()),
                    )
                    .direction
            val error = deg(acos(expected.vector().dot(r.vector()).coerceIn(-1.0, 1.0)))
            max = maxOf(max, error)
            assertTrue("$line actual=$r angularError=$error", error <= 0.1)
            if (c[0] == "Moon" && abs(expected.elevation) < 2) horizonMoons++
            if (c[0] == "HIP11767") assertTrue(abs(r.elevation - c[2].toDouble()) < 1.1)
        }
        assertEquals(280, lines.size)
        assertTrue(horizonMoons >= 4)
        println(
            "Astropy/ERFA fixtures=${lines.size}, max angular error=$max deg; lunar horizon cases=$horizonMoons"
        )
    }

    @Test
    fun catalogueAndVisibilityAndDateBounds() {
        assertEquals(21, ReferenceSky.stars.size)
        val site = Observer(-33.8688, 151.2093, 25.0)
        val t = Instant.parse("2026-11-17T18:00:00Z")
        assertTrue(ReferenceSky.aboveHorizon(t, site).all { it.direction.elevation > 0 })
        assertTrue(ReferenceSky.position("HIP11767", t, site).direction.elevation < 0)
        assertTrue(
            runCatching {
                    ReferenceSky.position("Moon", Instant.parse("2100-01-01T00:00:00Z"), site)
                }
                .isFailure
        )
    }
}
