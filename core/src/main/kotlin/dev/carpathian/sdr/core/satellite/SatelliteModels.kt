package dev.carpathian.sdr.core.satellite

import dev.carpathian.sdr.core.DemodMode
import dev.carpathian.sdr.core.ReceiverSettings
import java.time.Instant
import java.util.UUID
import kotlin.math.roundToLong

/** Heights are metres above the WGS84 ellipsoid, not mean sea level. Observer is stationary. */
data class Observer(val latitude: Double, val longitude: Double, val altitudeM: Double = 0.0) {
    init {
        require(latitude.isFinite() && latitude in -90.0..90.0)
        require(longitude.isFinite() && longitude in -180.0..180.0)
        require(altitudeM.isFinite() && altitudeM in -500.0..10000.0)
    }
}

data class SatelliteProfile(
    val id: String = UUID.randomUUID().toString(),
    val label: String,
    val downlinkHz: Long,
    val mode: DemodMode = DemodMode.NFM,
    val bandwidthHz: Int = 25000,
    val decoder: String? = null,
    val reference: String = "User entered",
    val referenceDate: String = "",
    val notes: String = "",
) {
    init {
        require(id.isNotBlank() && label.isNotBlank() && label.length <= 120)
        require(downlinkHz in 1..100_000_000_000L)
        require(notes.length <= 4096 && reference.length <= 1024 && referenceDate.length <= 64)
        require(decoder == null || decoder in setOf("SSTV", "APRS")) {
            "Only existing SSTV/APRS profiles are supported"
        }
        receiver() // Validate against existing demodulator bandwidths.
        require(decoder != "APRS" || mode == DemodMode.NFM)
    }

    fun receiver(): ReceiverSettings {
        val r = ReceiverSettings(mode = mode)
        return when (mode) {
            DemodMode.NFM -> r.copy(nfmBandwidthHz = bandwidthHz)
            DemodMode.AM -> r.copy(amBandwidthHz = bandwidthHz)
            DemodMode.USB,
            DemodMode.LSB -> r.copy(ssbBandwidthHz = bandwidthHz)
            DemodMode.WFM -> {
                require(bandwidthHz == 200000)
                r
            }
        }
    }
}

/** Identity is a catalogue number, independent of name and any TLE formatting limit. */
data class SatelliteEntry(
    val catalogNumber: Int,
    val name: String,
    val favorite: Boolean = false,
    val orbit: OrbitElements? = null,
    val profiles: List<SatelliteProfile> = emptyList(),
    val minimumElevation: Double? = null,
    val notificationMinutes: List<Int>? = null,
) {
    init {
        require(catalogNumber in 1..999999999 && name.isNotBlank())
        require(
            minimumElevation == null ||
                (minimumElevation.isFinite() && minimumElevation in 0.0..89.0)
        )
        require(notificationMinutes.orEmpty().all { it in ReminderPolicy.LEADS })
    }

    fun effectiveElevation(global: Double) = minimumElevation ?: global
}

data class OrbitElements(
    val catalogNumber: Int,
    val name: String,
    val epochUtc: String,
    val meanMotionRevDay: Double,
    val eccentricity: Double,
    val inclinationDeg: Double,
    val raanDeg: Double,
    val perigeeDeg: Double,
    val anomalyDeg: Double,
    val bstar: Double,
    val source: String,
    val retrievedUtc: String,
    val meanMotionDot: Double = 0.0,
    val meanMotionDdot: Double = 0.0,
) {
    init {
        require(catalogNumber in 1..999999999 && name.isNotBlank())
        require(Instant.parse(epochUtc).isAfter(Instant.parse("1972-01-01T00:00:00Z")))
        Instant.parse(retrievedUtc)
        require(meanMotionRevDay.isFinite() && meanMotionRevDay in 0.01..20.0)
        require(eccentricity.isFinite() && eccentricity in 0.0..<1.0)
        require(inclinationDeg.isFinite() && inclinationDeg in 0.0..180.0)
        require(listOf(raanDeg, perigeeDeg, anomalyDeg).all { it.isFinite() && it in 0.0..360.0 })
        require(listOf(bstar, meanMotionDot, meanMotionDdot).all { it.isFinite() })
    }

    /** Seven days is a conservative operational gate, not an orbit-accuracy guarantee. */
    fun tuningIssue(now: Instant): String? {
        val age = java.time.Duration.between(Instant.parse(epochUtc), now).seconds
        return when {
            age < -86400 -> "Orbit epoch is in the future"
            age > 7 * 86400 -> "Orbit older than seven days; update before tracking"
            else -> null
        }
    }
}

data class LookAngle(
    val time: Instant,
    val azimuthDeg: Double,
    val elevationDeg: Double,
    val rangeKm: Double,
    /** Positive when separation increases; includes observer rotation. */
    val rangeRateKmS: Double,
    val latitudeDeg: Double,
    val longitudeDeg: Double,
)

object ReceiveDoppler {
    const val LIGHT_KM_S = 299792.458

    fun deltaHz(nominalHz: Long, rangeRateKmS: Double): Long {
        require(nominalHz > 0 && rangeRateKmS.isFinite() && kotlin.math.abs(rangeRateKmS) < 100.0)
        return (-nominalHz * rangeRateKmS / LIGHT_KM_S).roundToLong()
    }

    fun frequencyHz(nominalHz: Long, rangeRateKmS: Double, manualOffsetHz: Long = 0): Long =
        Math.addExact(Math.addExact(nominalHz, manualOffsetHz), deltaHz(nominalHz, rangeRateKmS))
}

/** Curated receive examples, not transmission status. User edits are never re-seeded on refresh. */
object SatelliteExamples {
    fun issProfiles() =
        listOf(
            SatelliteProfile(
                "iss-sstv-uhf",
                "ISS SSTV UHF (scheduled)",
                437550000,
                decoder = "SSTV",
                reference = "https://www.ariss.org/upcoming-sstv-events.html",
                referenceDate = "2026-11-13",
                notes =
                    "Robot36 during announced UHF SSTV events. Availability is schedule-dependent; this is not live station status.",
            ),
            SatelliteProfile(
                "iss-aprs-uhf",
                "ISS packet / APRS UHF",
                437825000,
                decoder = "APRS",
                reference = "https://www.ariss.org/contact-the-iss.html",
                referenceDate = "2026-11-13",
                notes =
                    "1200-baud packet when configured for UHF packet; check the operating schedule.",
            ),
            SatelliteProfile(
                "iss-repeater",
                "ISS voice repeater",
                437800000,
                reference = "https://www.ariss.org/contact-the-iss.html",
                referenceDate = "2026-11-13",
                notes =
                    "Receive downlink only. Available when the station is configured as a voice repeater.",
            ),
            SatelliteProfile(
                "iss-sstv",
                "ISS SSTV (scheduled)",
                145800000,
                decoder = "SSTV",
                reference = "https://www.amsat.org/amateur-radio-on-the-iss/",
                referenceDate = "2026-11-12",
                notes =
                    "SSTV operates during announced events only. This profile does not indicate an active event.",
            ),
            SatelliteProfile(
                "iss-aprs",
                "ISS packet / APRS",
                145825000,
                decoder = "APRS",
                reference = "https://www.ariss.org/contact-the-iss.html",
                referenceDate = "2026-11-12",
                notes =
                    "1200-baud packet when the onboard station is configured for packet. Operating schedules change.",
            ),
        )
}
