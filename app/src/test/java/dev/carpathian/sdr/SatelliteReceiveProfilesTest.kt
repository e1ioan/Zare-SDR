package dev.carpathian.sdr

import com.google.gson.Gson
import dev.carpathian.sdr.core.satellite.*
import org.junit.Assert.*
import org.junit.Test

class SatelliteReceiveProfilesTest {
    @Test
    fun legacyDataGetsNewDownlinksWithoutChangingUserProfilesOrSelection() {
        val custom = SatelliteProfile("iss-sstv", "My SSTV", 145812345, decoder = "SSTV")
        val override = SatelliteProfile("iss-sstv-uhf", "My UHF", 437555000, decoder = "SSTV")
        val old =
            SatelliteData(
                entries = listOf(SatelliteEntry(25544, "ISS", profiles = listOf(custom, override))),
                selectedCatalogNumber = 25544,
                selectedProfileId = custom.id,
            )
        // Missing fields in old Gson data must start the migration rather than bypass it.
        val legacyJson = Gson().toJson(old).replace(",\"receiveCatalogVersion\":0", "")
        val upgraded =
            upgradeSatelliteReceiveProfiles(Gson().fromJson(legacyJson, SatelliteData::class.java))
        val profiles = upgraded.entries.single().profiles
        assertEquals(custom, profiles.first())
        assertEquals(override, profiles[1])
        assertEquals(4, profiles.size)
        assertEquals(
            setOf(145812345L, 437555000L, 437825000L, 437800000L),
            profiles.map { it.downlinkHz }.toSet(),
        )
        assertEquals(custom.id, upgraded.selectedProfileId)
        val deleted =
            upgraded.copy(entries = upgraded.entries.map { it.copy(profiles = listOf(custom)) })
        assertEquals(deleted, upgradeSatelliteReceiveProfiles(deleted))
    }

    @Test
    fun curatedReceiveProfilesIncludeUhfSstvAndStayWithinSupportedDecoders() {
        val profiles = SatelliteExamples.issProfiles()
        assertEquals(5, profiles.size)
        assertEquals(5, profiles.distinctBy { it.id }.size)
        assertEquals("SSTV", profiles.single { it.downlinkHz == 437550000L }.decoder)
        assertTrue(profiles.all { it.decoder in listOf(null, "SSTV", "APRS") })
        assertTrue(profiles.none { it.downlinkHz in listOf(144490000L, 145200000L, 145990000L) })
    }

    @Test
    fun migrationIsBoundedAndLeavesOtherSatellitesAlone() {
        val profiles = (0 until 32).map { SatelliteProfile("$it", "Custom $it", 145000000L + it) }
        val old =
            SatelliteData(
                entries =
                    listOf(
                        SatelliteEntry(25544, "ISS", profiles = profiles),
                        SatelliteEntry(12345, "Other"),
                    )
            )
        val updated = upgradeSatelliteReceiveProfiles(old)
        assertEquals(old.entries, updated.entries)
        assertEquals(1, updated.receiveCatalogVersion)
    }
}
