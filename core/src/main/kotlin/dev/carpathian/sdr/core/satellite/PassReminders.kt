package dev.carpathian.sdr.core.satellite

import java.time.Duration
import java.time.Instant
import kotlin.math.abs

data class PassReminderOverride(
    val catalogNumber: Int,
    val aosUtc: String,
    /** Empty is explicitly off. An absent override inherits the satellite defaults. */
    val minutes: List<Int>,
    val profileId: String? = null,
) {
    init {
        require(catalogNumber in 1..999999999)
        Instant.parse(aosUtc)
        require(
            minutes.distinct().size == minutes.size && minutes.all { it in ReminderPolicy.LEADS }
        )
    }
}

data class PassAlarm(
    val key: String,
    val catalogNumber: Int,
    val satellite: String,
    val aosUtc: String,
    val losUtc: String,
    val maximumElevation: Double,
    val profileId: String?,
    val profileLabel: String,
    val minutesBefore: Int,
    val triggerUtc: String,
)

object ReminderPolicy {
    val LEADS = setOf(30, 60, 120, 1440)
    const val MAX_ALARMS = 256
    const val MATCH_SECONDS = 15 * 60L

    fun overrideFor(
        cat: Int,
        aos: Instant,
        overrides: List<PassReminderOverride>,
    ): PassReminderOverride? =
        overrides
            .filter {
                it.catalogNumber == cat &&
                    abs(Duration.between(Instant.parse(it.aosUtc), aos).seconds) <= MATCH_SECONDS
            }
            .minByOrNull { abs(Duration.between(Instant.parse(it.aosUtc), aos).seconds) }

    fun plan(
        entries: List<SatelliteEntry>,
        passes: List<SatellitePass>,
        globalMinimum: Double,
        overrides: List<PassReminderOverride>,
        now: Instant,
    ): List<PassAlarm> {
        val byId = entries.associateBy { it.catalogNumber }
        val alarms = mutableListOf<PassAlarm>()
        passes.forEach { pass ->
            val entry = byId[pass.catalogNumber] ?: return@forEach
            val aos = pass.horizonRise ?: return@forEach
            if (aos <= now || pass.maximum.elevationDeg < entry.effectiveElevation(globalMinimum))
                return@forEach
            val own = overrideFor(entry.catalogNumber, aos, overrides)
            val leads = (own?.minutes ?: entry.notificationMinutes.orEmpty()).distinct()
            val profile =
                entry.profiles.firstOrNull { it.id == own?.profileId }
                    ?: entry.profiles.firstOrNull()
            for (lead in leads) {
                require(lead in LEADS)
                val trigger = aos.minusSeconds(lead * 60L)
                if (trigger <= now) continue // No immediate replay of already missed reminders.
                alarms +=
                    PassAlarm(
                        "${entry.catalogNumber}:${aos.epochSecond}:$lead",
                        entry.catalogNumber,
                        entry.name,
                        aos.toString(),
                        (pass.horizonSet ?: aos.plusSeconds(3600)).toString(),
                        pass.maximum.elevationDeg,
                        profile?.id,
                        profile?.label ?: "No receive profile",
                        lead,
                        trigger.toString(),
                    )
            }
        }
        return alarms.sortedBy { Instant.parse(it.triggerUtc) }.take(MAX_ALARMS)
    }

    fun alreadyDelivered(alarm: PassAlarm, delivered: List<PassAlarm>): Boolean =
        delivered.any {
            it.catalogNumber == alarm.catalogNumber &&
                it.minutesBefore == alarm.minutesBefore &&
                abs(
                    Duration.between(Instant.parse(it.aosUtc), Instant.parse(alarm.aosUtc)).seconds
                ) <= MATCH_SECONDS
        }
}
