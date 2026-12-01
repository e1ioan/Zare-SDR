package dev.carpathian.sdr

import dev.carpathian.sdr.core.decoders.IqClock
import dev.carpathian.sdr.core.decoders.voice.*
import org.junit.Assert.*
import org.junit.Test

class DmrLocationPresentationTest {
    private fun event(
        n: Long,
        location: VoiceLocation = VoiceLocation(VoiceFixValidity.VALID, 0.0, 0.0),
    ) =
        VoiceDataEvent(
            VoiceDataKind.LOCATION_REPORT,
            VoiceSource(IqClock("live", "segment", 1024000, 446193750), 446193750),
            1,
            1,
            1,
            VoiceDataPosition(n + (1L shl 33), 1),
            VoiceDataPosition(n + (1L shl 33), 2),
            6349,
            9999,
            null,
            1,
            VoiceInputKind.MOBILE,
            false,
            2,
            3,
            VoiceDataFormat.NMEA_RMC,
            VoicePrivacy.CLEAR,
            VoiceDataReason.NONE,
            19,
            sequence = n,
            location = location,
        )

    @Test
    fun focusOwnsExactReportWhileStationMoves() {
        val store = DmrMessageStore()
        store.accept(event(1), store.epoch())
        val report = store.snapshot().locations.single()
        val focus = dmrReportMapFocus(report)!!
        store.accept(event(2, VoiceLocation(VoiceFixValidity.VALID, 41.0, -8.0)), store.epoch())
        assertEquals(0.0, focus.position.latitude, 0.0)
        assertEquals(0.0, focus.position.longitude, 0.0)
        assertEquals(41.0, store.snapshot().targets.single().position!!.latitude, 0.0)
        assertEquals(8589934593L, focus.position.sample)
        assertTrue(dmrLocationDetails(report).contains("8589934593+2/3"))
        assertTrue(dmrLocationDetails(report).contains("Reception source time: unknown"))
    }

    @Test
    fun invalidFixAndSmsDoNotMoveOrRefreshStation() {
        val store = DmrMessageStore()
        store.accept(event(1), store.epoch())
        val station = store.snapshot().targets.single()
        val invalid = event(2, VoiceLocation(VoiceFixValidity.INVALID, null, null))
        store.accept(invalid, store.epoch())
        val invalidReport = store.snapshot().locations.first()
        assertNull(dmrReportMapFocus(invalidReport))
        assertEquals("No valid fix", dmrLocationSummary(invalidReport))
        val sms =
            event(3)
                .copy(
                    kind = VoiceDataKind.MESSAGE,
                    format = VoiceDataFormat.ETSI_UDP_TEXT,
                    validation = 3,
                    location = null,
                    text = "hello",
                )
        store.accept(sms, store.epoch())
        assertEquals(station, store.snapshot().targets.single())
        assertTrue(dmrSameStation(sms, station.let { (it.lastReport as DmrPacketReport).event }))
        assertFalse(dmrSameStation(sms.copy(revision = 2), event(1)))
        assertEquals(1, store.snapshot().messages.size)
    }

    @Test
    fun boundedReportHistoryAndClearRejectAlreadyDrainedBatch() {
        val store = DmrMessageStore()
        for (n in 1L..110) store.accept(event(n), store.epoch())
        assertEquals(100, store.snapshot().locations.size)
        assertEquals(64, store.snapshot().targets.single().trail.size)
        val epoch = store.epoch()
        store.clear()
        store.accept(event(111), epoch)
        assertTrue(store.snapshot().locations.isEmpty())
        assertTrue(store.snapshot().targets.isEmpty())
        store.accept(event(112), store.epoch())
        assertEquals(1, store.snapshot().targets.single().trail.size)
    }

    @Test
    fun duplicateAndNewSourceDoNotJoinTrails() {
        val store = DmrMessageStore()
        store.accept(event(1), store.epoch())
        store.accept(event(2).copy(duplicate = true), store.epoch())
        assertEquals(1, store.snapshot().targets.single().trail.size)
        store.accept(
            event(3)
                .copy(
                    source = VoiceSource(IqClock("replay", "other", 1024000, 446193750), 446193750)
                ),
            store.epoch(),
        )
        assertEquals(2, store.snapshot().targets.size)
        assertTrue(store.snapshot().targets.all { it.trail.size == 1 })
    }

    @Test
    fun checksumOverrideRemainsVisibleInDetails() {
        val good = event(1)
        val e =
            good.copy(validation = 3, location = good.location!!.copy(nmeaChecksumValid = false))
        val report = DmrPacketReport(e, "override")
        assertNotNull(dmrReportMapFocus(report))
        assertTrue(dmrLocationDetails(report).contains("NMEA checksum INVALID"))
        assertFalse(dmrLocationDetails(report).contains("NMEA checksum verified"))
    }
}
