package dev.carpathian.sdr.core.satellite

import java.time.Instant
import kotlin.test.*

class PassRemindersTest {
    private val now = Instant.parse("2026-11-12T00:00:00Z")

    private fun pass(cat: Int, seconds: Long, elevation: Double = 50.0): SatellitePass {
        val rise = now.plusSeconds(seconds)
        return SatellitePass(
            cat,
            rise,
            rise.plusSeconds(600),
            LookAngle(rise.plusSeconds(300), 90.0, elevation, 500.0, -1.0, 10.0, 20.0),
            rise,
            rise.plusSeconds(600),
            false,
            false,
        )
    }

    private fun entry(
        cat: Int,
        minimum: Double? = null,
        leads: List<Int> = listOf(30, 60, 120, 1440),
    ) =
        SatelliteEntry(
            cat,
            "Satellite $cat",
            false,
            profiles =
                listOf(SatelliteProfile(label = "SSTV", downlinkHz = 145800000, decoder = "SSTV")),
            minimumElevation = minimum,
            notificationMinutes = leads,
        )

    @Test
    fun allLeadCombinationsAndAllSatellitesUseOneChronologicalPlan() {
        val p1 = pass(1, 172800)
        val p2 = pass(2, 180000)
        val result =
            ReminderPolicy.plan(listOf(entry(1), entry(2)), listOf(p2, p1), 20.0, emptyList(), now)
        assertEquals(8, result.size)
        assertEquals(
            result.map { Instant.parse(it.triggerUtc) }.sorted(),
            result.map { Instant.parse(it.triggerUtc) },
        )
        assertEquals(setOf(30, 60, 120, 1440), result.map { it.minutesBefore }.toSet())
        assertEquals(setOf(1, 2), result.map { it.catalogNumber }.toSet())
        assertTrue(result.all { it.profileLabel == "SSTV" })
    }

    @Test
    fun minimumOverrideReplacesGlobalAndPassOverrideCanEnableOrDisable() {
        val entries = listOf(entry(1, minimum = 45.0), entry(2, minimum = 10.0))
        val p1 = pass(1, 172800, 40.0)
        val p2 = pass(2, 172800, 15.0)
        assertEquals(
            listOf(2, 2, 2, 2),
            ReminderPolicy.plan(entries, listOf(p1, p2), 30.0, emptyList(), now).map {
                it.catalogNumber
            },
        )
        val off = PassReminderOverride(2, p2.horizonRise.toString(), emptyList())
        assertTrue(ReminderPolicy.plan(entries, listOf(p1, p2), 30.0, listOf(off), now).isEmpty())
        val on = off.copy(minutes = listOf(30, 1440))
        assertEquals(2, ReminderPolicy.plan(entries, listOf(p2), 30.0, listOf(on), now).size)
    }

    @Test
    fun orbitRefreshMatchesSamePassButDoesNotDuplicateDeliveredAlerts() {
        val p = pass(1, 172800)
        val override = PassReminderOverride(1, p.horizonRise.toString(), listOf(30))
        val first =
            ReminderPolicy.plan(listOf(entry(1)), listOf(p), 20.0, listOf(override), now).single()
        val moved = pass(1, 172920)
        val next =
            ReminderPolicy.plan(listOf(entry(1)), listOf(moved), 20.0, listOf(override), now)
                .single()
        assertNotEquals(first.triggerUtc, next.triggerUtc)
        assertTrue(ReminderPolicy.alreadyDelivered(next, listOf(first)))
        assertFalse(ReminderPolicy.alreadyDelivered(next.copy(minutesBefore = 60), listOf(first)))
    }

    @Test
    fun missedOffsetsAreNotReplayedAndContinuousVisibilityHasNoAosAlarm() {
        val p = pass(1, 3600)
        val result = ReminderPolicy.plan(listOf(entry(1)), listOf(p), 0.0, emptyList(), now)
        assertEquals(listOf(30), result.map { it.minutesBefore })
        assertTrue(
            ReminderPolicy.plan(
                    listOf(entry(1)),
                    listOf(p.copy(horizonRise = null, continuouslyVisible = true)),
                    0.0,
                    emptyList(),
                    now,
                )
                .isEmpty()
        )
    }

    @Test
    fun changingGlobalFilterRecomputesEligibilityAndRegistryIsBounded() {
        val passes = (1..400).map { pass(1, 172800 + it * 7200L, 35.0) }
        assertEquals(
            256,
            ReminderPolicy.plan(listOf(entry(1)), passes, 20.0, emptyList(), now).size,
        )
        assertTrue(ReminderPolicy.plan(listOf(entry(1)), passes, 45.0, emptyList(), now).isEmpty())
        assertFails { entry(1, minimum = 90.0) }
        assertFails { PassReminderOverride(1, now.toString(), listOf(60, 60)) }
    }
}
