package dev.carpathian.sdr

import dev.carpathian.sdr.core.*
import org.junit.Assert.*
import org.junit.Test

class RtlDeviceProfileTest {
    private fun id(tuner: Int, manufacturer: String = "", product: String = "") =
        RtlDeviceIdentity(manufacturer, product, "serial-123", tuner)

    @Test
    fun rangeTableHasInclusiveBoundsAndRejectsOutsideEachTuner() {
        for ((identity, range) in
            listOf(
                id(6, "RTLSDRBlog", "Blog V4") to (500_000L..1_766_000_000L),
                id(5) to (24_000_000L..1_766_000_000L),
                id(6) to (24_000_000L..1_766_000_000L),
                id(1) to (52_000_000L..2_200_000_000L),
                id(2) to (22_000_000L..948_600_000L),
                id(3) to (22_000_000L..1_100_000_000L),
                id(4) to (146_000_000L..924_000_000L),
                id(0) to (24_000_000L..1_766_000_000L),
            )) {
            val caps = RtlDeviceProfiles.capabilities(identity, 29)
            assertEquals(range, caps.frequencyRangeHz)
            for (rate in caps.sampleRates) {
                caps.validate(RadioConfig(range.first, rate))
                caps.validate(RadioConfig(range.last, rate))
                for (hz in listOf(range.first - 1, range.last + 1)) assertThrows(
                    IllegalArgumentException::class.java
                ) {
                    caps.validate(RadioConfig(hz, rate))
                }
            }
        }
    }

    @Test
    fun blogV4NeedsBothExactDriverStringsAndR828d() {
        for (identity in listOf(id(6, "RTLSDRBlog", "Blog V4"))) {
            val caps = RtlDeviceProfiles.capabilities(identity, 29)
            for (hz in
                listOf(500_000L, 1_000_000L, 7_000_000L, 28_799_999L, 28_800_000L, 28_800_001L)) {
                caps.validate(RadioConfig(hz))
                assertTrue(caps.sampleRatesAt(hz).isNotEmpty())
            }
        }
        for (identity in
            listOf(
                id(5, "RTLSDRBlog", "Blog V4"),
                id(6, "Other", "Blog V4"),
                id(6, "RTLSDRBlog", "V4L"),
                id(6, "rtlsdrblog", "Blog V4"),
                id(6, "RTLSDRBlog", "Blog V4 "),
                id(6, "RTLSDRBlog", "Blog V4").copy(usbStringsStatus = -1),
            )) assertFalse(identity.blogV4)
    }

    @Test
    fun e4000GapIsRejectedByAllCapabilityEntryPoints() {
        val caps = RtlDeviceProfiles.capabilities(id(1), 29)
        for (hz in listOf(1_100_000_000L, 1_175_000_000L, 1_250_000_000L)) {
            assertTrue(caps.sampleRatesAt(hz).isEmpty())
            assertNull(caps.modeFor(RadioConfig(hz)))
            assertThrows(IllegalArgumentException::class.java) { caps.validate(RadioConfig(hz)) }
        }
        caps.validate(RadioConfig(1_099_999_999))
        caps.validate(RadioConfig(1_250_000_001))
    }

    @Test
    fun undiscoveredSourceAllowsProbeButOpenedDeviceOwnsValidation() {
        RtlDeviceProfiles.undiscovered.validate(RadioConfig(7_000_000))
        val caps = RtlDeviceProfiles.capabilities(id(5), 3)
        assertThrows(IllegalArgumentException::class.java) { caps.validate(RadioConfig(7_000_000)) }
        assertThrows(IllegalArgumentException::class.java) {
            caps.validate(RadioConfig(gainIndex = 3))
        }
    }

    @Test
    fun identityFieldsAreHonestBoundedAndSafeForLogs() {
        val identity =
            RtlDeviceIdentity.fromNative(arrayOf("RTLSDRBlog", "Blog V4", "abc\nFORGED", "6", "0"))
        assertTrue(identity.blogV4)
        assertTrue(identity.text().contains("Serial: abc FORGED"))
        assertTrue(identity.text().contains("Tuner: R828D"))
        val failed =
            RtlDeviceIdentity.fromNative(arrayOf("RTLSDRBlog", "Blog V4", "123", "6", "-7"))
        assertFalse(failed.blogV4)
        assertTrue(failed.text().contains("unavailable (-7)"))
        assertTrue(failed.text().contains("Manufacturer: Unknown"))
    }
}
