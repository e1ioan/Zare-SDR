package dev.carpathian.sdr.core.satellite.pointing

import dev.carpathian.sdr.core.satellite.*
import java.time.Instant
import org.junit.Assert.*
import org.junit.Test

class PointingTargetTest {
    @Test
    fun horizonAosNotElevationThresholdAndEndedPassNotInventedTarget() {
        val rise = Instant.parse("2026-11-17T12:00:00Z")
        val peak = LookAngle(rise.plusSeconds(300), 90.0, 45.0, 1000.0, 0.0, 0.0, 0.0)
        val pass =
            SatellitePass(
                1,
                rise,
                rise.plusSeconds(600),
                peak,
                rise.plusSeconds(100),
                rise.plusSeconds(500),
                false,
                false,
            )
        val calls = mutableListOf<Instant>()
        fun look(t: Instant) = AzEl(90.0, if (t == rise) 0.0 else 30.0).also { calls.add(t) }
        val before = targetForPass(rise.minusSeconds(60), pass, ::look)
        assertEquals(PointingPhase.BEFORE, before.phase)
        assertEquals(listOf(rise), calls)
        assertEquals(0.0, before.direction!!.elevation, 0.0)
        calls.clear()
        val during = targetForPass(rise.plusSeconds(300), pass, ::look)
        assertEquals(3, during.future.size)
        assertEquals(4, calls.size)
        val ended = targetForPass(rise.plusSeconds(600), pass, ::look)
        assertEquals(PointingPhase.ENDED, ended.phase)
        assertNull(ended.direction)
    }

    @Test
    fun independentlyOwnedOrbitTargetCost() {
        val e =
            OrbitElements(
                25544,
                "Synthetic ISS",
                "2026-11-17T00:00:00Z",
                15.5,
                0.001,
                51.6,
                12.3,
                40.0,
                30.0,
                0.0001,
                "generated fixture",
                "2026-11-17T00:00:00Z",
            )
        val o = SatelliteOrbit(e)
        val t = Instant.parse("2026-11-17T12:00:00Z")
        val site = Observer(41.1, -8.6, 100.0)
        repeat(100) { o.look(t.plusSeconds(it.toLong()), site) }
        val durations =
            (1..1000)
                .map { i ->
                    val start = System.nanoTime()
                    o.look(t.plusMillis(i * 100L), site)
                    System.nanoTime() - start
                }
                .sorted()
        println(
            "Pointing host look(): p50=${durations[500]/1000.0}us p95=${durations[950]/1000.0}us max=${durations.last()/1000.0}us; 5Hz x 4 looks, independently owned propagator"
        )
    }
}
