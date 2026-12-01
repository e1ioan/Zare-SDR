package dev.carpathian.sdr.core

import kotlin.test.*

class RegionalBandsTest {
    @Test
    fun everyRegionReferencesUsableBandShortcuts() {
        val regions = RegionalBands.regions.filterNot { it.id == RegionalBands.ORIGINAL }
        assertEquals(23, regions.size)
        assertEquals(433, regions.sumOf { it.bands.size })
        assertEquals(90, regions.flatMap { it.bands }.toSet().size)
        assertEquals(RegionalBands.definitions.keys, regions.flatMap { it.bands }.toSet())
        for (r in regions) for (id in r.bands) {
            val band = RegionalBands.definitions.getValue(id)
            assertTrue(band.entryHz in band.band.low..band.band.high)
        }
        val air = RegionalBands.definitions.values.single { it.stepHz == 8333L }
        assertEquals(136_991_667L, air.band.high)
    }

    @Test
    fun countryAndWorldwideCanBeCombinedWithoutLosingLegitimateVariants() {
        fun selected(vararg ids: String) =
            RegionalBands.visible(emptyList(), ids.toSet(), emptySet())
        assertEquals(44, selected("worldwide", "brazil").size)
        assertEquals(21, selected("germany", "europe").size)
        assertEquals(selected("europe", "germany"), selected("germany", "europe"))
        val cb = selected("europe").filter { it.band.low == 26_965_000L }
        assertEquals(
            setOf(DemodMode.AM, DemodMode.NFM, DemodMode.USB, DemodMode.LSB),
            cb.map { it.receiver.mode }.toSet(),
        )
        assertEquals(
            DemodMode.USB,
            KnownBands.match(cb, 27_385_000L, DemodMode.USB)?.receiver?.mode,
        )
        val fm = selected("united_states", "brazil").single { it.band.label.contains("(extended)") }
        assertEquals(
            fm,
            KnownBands.match(selected("united_states", "brazil"), 98_100_000, DemodMode.WFM, fm.id),
        )
        assertEquals(
            98_300_000L,
            TuningGrid.stepped(fm.entryHz, 1, fm.stepHz, DemodMode.WFM, band = fm),
        )
        assertEquals(97_900_000L, TuningGrid.snap(97_955_000, fm.stepHz, DemodMode.WFM, band = fm))
        val us70 = selected("united_states").single { it.band.label == "70cm amateur" }
        assertEquals(
            446_025_000L,
            TuningGrid.stepped(us70.entryHz, 1, us70.stepHz, DemodMode.NFM, band = us70),
        )
    }
}
