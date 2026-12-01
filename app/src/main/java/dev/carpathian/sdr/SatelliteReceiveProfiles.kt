package dev.carpathian.sdr

import dev.carpathian.sdr.core.satellite.SatelliteExamples

/** One-time additive migration. Never replace custom profiles or resurrect later deletions. */
internal fun upgradeSatelliteReceiveProfiles(data: SatelliteData): SatelliteData {
    if (data.receiveCatalogVersion >= 1) return data
    val additions =
        SatelliteExamples.issProfiles().filter {
            it.id in setOf("iss-sstv-uhf", "iss-aprs-uhf", "iss-repeater")
        }
    return data.copy(
        receiveCatalogVersion = 1,
        entries =
            data.entries.map { entry ->
                if (entry.catalogNumber != 25544) entry
                else
                    entry.copy(
                        profiles =
                            entry.profiles +
                                additions
                                    .filter { p -> entry.profiles.none { it.id == p.id } }
                                    .take((32 - entry.profiles.size).coerceAtLeast(0))
                    )
            },
    )
}
