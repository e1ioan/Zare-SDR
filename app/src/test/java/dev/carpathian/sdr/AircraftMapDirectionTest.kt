package dev.carpathian.sdr

import dev.carpathian.sdr.core.decoders.*
import dev.carpathian.sdr.core.decoders.adsb.*
import org.junit.Assert.*
import org.junit.Test

class AircraftMapDirectionTest {
    private val clock = IqClock("rx", "one", 2000000, 1090000000)

    private fun point(lat: Double, lon: Double, second: Long, source: IqClock = clock) =
        ReceivedPosition(lat, lon, source, second * source.sampleRate)

    private fun target(
        current: ReceivedPosition,
        before: ReceivedPosition? = null,
    ): ReceivedTarget {
        val report =
            object : PacketReport {
                override val protocol = "adsb"
                override val source = current.source
                override val observedSample = current.sample
            }
        return ReceivedTarget(
            "adsb:icao:123456",
            "adsb",
            "Test",
            report,
            current,
            listOfNotNull(before, current),
            ReceivedKind.AIRCRAFT,
        )
    }

    @Test
    fun derivesCardinalDirectionsAndCrossesDateline() {
        assertEquals(
            90.0,
            aircraftMapBearing(target(point(0.0, 1.0, 10), point(0.0, 0.0, 1)))!!,
            .01,
        )
        assertEquals(
            0.0,
            aircraftMapBearing(target(point(1.0, 0.0, 10), point(0.0, 0.0, 1)))!!,
            .01,
        )
        assertEquals(
            270.0,
            aircraftMapBearing(target(point(0.0, -1.0, 10), point(0.0, 0.0, 1)))!!,
            .01,
        )
        assertEquals(
            90.0,
            aircraftMapBearing(target(point(0.0, -179.9, 10), point(0.0, 179.9, 1)))!!,
            .01,
        )
    }

    @Test
    fun cannotInventCourseFromOnePointJitterWrongClockOrStaleTrail() {
        val current = point(41.0, -8.0, 200)
        assertNull(aircraftMapBearing(target(current)))
        assertNull(aircraftMapBearing(target(current, point(41.000001, -8.000001, 199))))
        assertNull(
            aircraftMapBearing(
                target(current, point(40.9, -8.0, 190, clock.copy(segmentId = "two")))
            )
        )
        assertNull(aircraftMapBearing(target(current, point(40.9, -8.0, 1))))
        assertNull(aircraftMapBearing(target(current, point(40.9, -8.0, 201))))
    }

    @Test
    fun recentDecodedGroundTrackWinsButMagneticHeadingDoesNot() {
        val base = target(point(0.0, 1.0, 10), point(0.0, 0.0, 1))
        val velocity = AdsbReport.Velocity(100.0, 180.0, 12.0, null, null, null, false, null)
        val aircraft =
            Aircraft(
                "123456",
                AircraftField(Unit, clock, 20_000_000),
                velocity = AircraftField(velocity, clock, 20_000_000),
            )
        assertEquals(180.0, aircraftMapBearing(base.copy(aircraft = aircraft))!!, 0.0)
        assertEquals(
            90.0,
            aircraftMapBearing(
                base.copy(
                    aircraft =
                        aircraft.copy(
                            velocity =
                                AircraftField(velocity.copy(trackDegrees = null), clock, 20_000_000)
                        )
                )
            )!!,
            .01,
        )
        assertNull(
            aircraftMapBearing(
                base.copy(
                    aircraft =
                        aircraft.copy(
                            velocity =
                                AircraftField(
                                    velocity.copy(groundSpeedKnots = 0.0),
                                    clock,
                                    20_000_000,
                                )
                        )
                )
            )
        )
    }
}
