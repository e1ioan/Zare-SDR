package dev.carpathian.sdr

import java.util.Locale
import org.junit.Assert.*
import org.junit.Test

class SatellitePresentationTest {
    @Test
    fun elevationBadgeThresholds() {
        for ((angle, label) in
            listOf(
                0.0 to "Low",
                19.999 to "Low",
                20.0 to "Fair",
                29.999 to "Fair",
                30.0 to "Good",
                44.999 to "Good",
                45.0 to "Excellent",
                90.0 to "Excellent",
            )) assertEquals(label, SatellitePassQuality.at(angle).label)
    }

    @Test
    fun frequencyInputsPreserveWholeHertzWithoutRounding() {
        for (hz in listOf(1L, 145800000L, 437123456L, 100000000000L)) assertEquals(
            hz,
            satelliteParseUnit(satelliteUnitInput(hz, 6), 6),
        )
        assertEquals(145800001L, satelliteParseUnit("145,800001", 6))
        assertEquals(-25000L, satelliteParseUnit("-25.000", 3))
        assertEquals(2800L, satelliteParseUnit("2.8", 3))
        assertNull(satelliteParseUnit("145.8000001", 6))
        assertNull(satelliteParseUnit("NaN", 6))
        assertNull(satelliteParseUnit("1e30", 6))
    }

    @Test
    fun displayedFrequencyKeepsDopplerPrecision() {
        val original = Locale.getDefault()
        try {
            Locale.setDefault(Locale.US)
            assertEquals("145.800001 MHz", satelliteFrequency(145800001))
            assertEquals("-3.501 kHz", satelliteOffset(-3501))
            Locale.setDefault(Locale.GERMANY)
            assertEquals("145,800001 MHz", satelliteFrequency(145800001))
        } finally {
            Locale.setDefault(original)
        }
    }

    @Test
    fun compassFilterTakesShortestPathThroughNorth() {
        val clockwise = SatelliteHeadingFilter()
        assertEquals(350.0, clockwise.update(350.0), 1e-6)
        assertEquals(354.0, clockwise.update(10.0), 1e-6)
        val anticlockwise = SatelliteHeadingFilter()
        assertEquals(10.0, anticlockwise.update(10.0), 1e-6)
        assertEquals(6.0, anticlockwise.update(350.0), 1e-6)
    }
}
