package dev.carpathian.sdr

import dev.carpathian.sdr.core.satellite.*
import java.time.Instant
import java.time.ZoneId
import org.junit.Assert.*
import org.junit.Test

class SatelliteClockTest {
    private val rise = Instant.parse("2026-11-13T10:00:00Z")
    private val pass =
        SatellitePass(
            25544,
            rise,
            rise.plusSeconds(600),
            LookAngle(rise.plusSeconds(240), 90.0, 65.0, 500.0, 0.0, 20.0, 15.0),
            rise,
            rise.plusSeconds(600),
            false,
            false,
        )

    @Test
    fun secondsLocalTimeAndMidnight() {
        assertEquals("10:00:07", satelliteClockText(rise.plusSeconds(7), ZoneId.of("UTC")))
        assertEquals(
            "12:00:07",
            satelliteClockText(rise.plusSeconds(7), ZoneId.of("Europe/Bucharest")),
        )
        assertEquals(
            "00:00:01",
            satelliteClockText(Instant.parse("2026-11-13T23:00:01Z"), ZoneId.of("Europe/Paris")),
        )
    }

    @Test
    fun asymmetricPassRisesToPeakThenFallsToLos() {
        fun at(seconds: Long) = satelliteClockPhase(rise.plusSeconds(seconds), pass)
        assertEquals(SatelliteClockPhase("Upcoming", 0f), at(-1))
        assertEquals(SatelliteClockPhase("Approaching", 0f), at(0))
        assertEquals(SatelliteClockPhase("Approaching", .5f), at(120))
        assertEquals(SatelliteClockPhase("At peak", 1f), at(240))
        assertEquals(SatelliteClockPhase("Departing", .5f), at(420))
        assertEquals(SatelliteClockPhase("Departed", 0f), at(600))
    }

    @Test
    fun unknownBoundsDoNotInventPassProgress() {
        assertNull(satelliteClockPhase(rise, null).level)
        assertNull(satelliteClockPhase(rise, pass.copy(horizonRise = null)).level)
        assertNull(satelliteClockPhase(rise, pass.copy(continuouslyVisible = true)).level)
    }
}
