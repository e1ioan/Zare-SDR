package dev.carpathian.sdr

import org.junit.Assert.*
import org.junit.Test

class SatelliteTabHistoryTest {
    @Test
    fun backRetracesVisitedTabsWithoutAppending() {
        var history = SatelliteTabHistory.initial
        for (page in
            listOf(SatellitePage.LIVE, SatellitePage.SATELLITES, SatellitePage.SETTINGS)) history =
            SatelliteTabHistory.open(history, page)
        for (expected in
            listOf(SatellitePage.SATELLITES, SatellitePage.LIVE, SatellitePage.PASSES)) {
            history = SatelliteTabHistory.back(history)
            assertEquals(expected.name, history.last())
        }
        assertEquals(1, history.size) // Workspace handler disables; Main owns the next Back.
    }

    @Test
    fun catalogueDetailAndSettingsReturnToTheirPreviousViews() {
        val catalogue =
            SatelliteTabHistory.open(SatelliteTabHistory.initial, SatellitePage.SATELLITES)
        val detail = SatelliteTabHistory.open(catalogue, SatellitePage.DETAIL)
        val settings = SatelliteTabHistory.open(detail, SatellitePage.SETTINGS)
        assertEquals(detail, SatelliteTabHistory.back(settings))
        assertEquals(catalogue, SatelliteTabHistory.back(detail))
        assertEquals(
            SatelliteTabHistory.initial,
            SatelliteTabHistory.back(detail, splitLayout = true),
        )
        assertEquals(catalogue, SatelliteTabHistory.open(detail, SatellitePage.SATELLITES))
    }

    @Test
    fun directDetailAndSameTabSelectionDoNotCreateBackLoops() {
        val live = SatelliteTabHistory.open(SatelliteTabHistory.initial, SatellitePage.LIVE)
        assertEquals(live, SatelliteTabHistory.open(live, SatellitePage.LIVE))
        val detail = SatelliteTabHistory.open(live, SatellitePage.DETAIL)
        val catalogue = SatelliteTabHistory.open(detail, SatellitePage.SATELLITES)
        assertEquals(live, SatelliteTabHistory.back(catalogue))
        assertEquals(SatellitePage.DETAIL, SatellitePage.at(2, true))
    }

    @Test
    fun boundedHistoryKeepsPassesAsRoot() {
        var history = SatelliteTabHistory.initial
        repeat(100) {
            history =
                SatelliteTabHistory.open(
                    history,
                    if (it % 2 == 0) SatellitePage.LIVE else SatellitePage.SETTINGS,
                )
        }
        assertEquals(32, history.size)
        assertEquals(SatellitePage.PASSES.name, history.first())
        repeat(31) { history = SatelliteTabHistory.back(history) }
        assertEquals(SatelliteTabHistory.initial, history)
    }
}
