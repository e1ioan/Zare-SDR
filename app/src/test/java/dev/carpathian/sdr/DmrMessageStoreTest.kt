package dev.carpathian.sdr

import dev.carpathian.sdr.core.decoders.IqClock
import dev.carpathian.sdr.core.decoders.voice.*
import org.junit.Assert.*
import org.junit.Test

class DmrMessageStoreTest {
    @Test
    fun shortDataFormatsRetainTextWithoutInventedNetworkChecksums() {
        val store = DmrMessageStore()
        val d = event(1).copy(format = VoiceDataFormat.ETSI_UDP_TEXT, sap = 3, validation = 3)
        val h =
            event(2)
                .copy(format = VoiceDataFormat.BAOFENG_H_SMS, dpf = 13, sap = 10, validation = 3)
        for (message in listOf(d, h)) {
            store.accept(message, store.epoch())
            val details = dmrMessageDetails(message)
            assertTrue(details.contains("header / packet CRC verified"))
            assertFalse(details.contains("IPv4"))
            assertFalse(details.contains("UDP"))
            assertTrue(details.contains(message.text!!))
        }
        assertEquals(listOf(h, d), store.snapshot().messages)
        assertEquals("D-SMS", dmrMessageFormat(d))
        assertEquals("H-SMS (experimental)", dmrMessageFormat(h))
        assertTrue(
            dmrMessageDetails(event(3).copy(validation = 15))
                .contains("IPv4 checksum verified; UDP checksum verified")
        )
    }

    private fun event(n: Long) =
        VoiceDataEvent(
            VoiceDataKind.MESSAGE,
            VoiceSource(IqClock("rf", "segment", 1024000, 433000000), 433000000),
            1,
            1,
            1,
            VoiceDataPosition(n + (1L shl 33), 1),
            VoiceDataPosition(n + (1L shl 33), 2),
            n,
            9999,
            null,
            1,
            VoiceInputKind.MOBILE,
            true,
            2,
            4,
            VoiceDataFormat.MOTOROLA_TMS,
            VoicePrivacy.CLEAR,
            VoiceDataReason.NONE,
            7,
            text = "Test 📡",
            sequence = n,
        )

    @Test
    fun boundedHistoryRetainsExactEventsAndDistinctRepeatedText() {
        val s = DmrMessageStore()
        for (i in 1L..105L) s.accept(event(i), s.epoch())
        val h = s.snapshot()
        assertEquals(100, h.messages.size)
        assertEquals(100, h.stations.size)
        assertEquals(5L, h.evicted)
        assertEquals(event(105), h.messages.first())
        assertEquals(6L, h.messages.last().sequence)
        s.accept(event(106).copy(radio = 105, duplicate = true), s.epoch())
        assertTrue(s.snapshot().messages.first().duplicate)
        assertEquals(100, s.snapshot().stations.size)
    }

    @Test
    fun clearRejectsInFlightBatchAndDeletionPreservesStationHistory() {
        val s = DmrMessageStore()
        val old = s.epoch()
        s.accept(event(1), old)
        s.delete(1)
        assertTrue(s.snapshot().messages.isEmpty())
        assertEquals(1, s.snapshot().stations.size)
        s.clear()
        s.accept(event(2), old)
        assertTrue(s.snapshot().messages.isEmpty())
        s.accept(event(3), s.epoch())
        assertEquals(1, s.snapshot().messages.size)
    }

    @Test
    fun unsupportedMetadataNeverBecomesMessageAndDetailsKeepUnknownSlotAndClock() {
        val s = DmrMessageStore()
        val m = event(1)
        s.accept(
            m.copy(
                kind = VoiceDataKind.UNSUPPORTED,
                text = null,
                protection = VoicePrivacy.PROTECTED,
            ),
            s.epoch(),
        )
        assertTrue(s.snapshot().messages.isEmpty())
        val details = dmrMessageDetails(m)
        assertTrue(details.contains("slot unknown"))
        assertTrue(details.contains("8589934593+1/3"))
        assertTrue(details.contains("not verified / absent"))
        assertTrue(details.contains("Transmitted time: unknown"))
    }

    @Test
    fun receivedGnssTextAndSmsCoordinatesUseExistingMapReports() {
        val raw = "\$GPRMC,001405.000,A,4100.0000,N,00800.0000,W,0.00,0.00,161126,,,A\u0000"
        val p = DmrReceivedCoordinates.parse(raw, 3)!!
        val gnss =
            event(1)
                .copy(
                    kind = VoiceDataKind.LOCATION_REPORT,
                    format = VoiceDataFormat.NMEA_RMC,
                    sap = 3,
                    validation = 3,
                    text = raw,
                    location = p,
                )
        val sms =
            event(2)
                .copy(
                    validation = 3,
                    text = "lat=41.0000 lon=-8.0000",
                    location = DmrReceivedCoordinates.parse("lat=41.0000 lon=-8.0000", 3),
                )
        val store = DmrMessageStore()
        for (e in listOf(gnss, sms)) store.accept(e, store.epoch())
        val snapshot = store.snapshot()
        assertEquals(listOf(sms, gnss), snapshot.messages)
        assertEquals(2, snapshot.locations.size)
        assertEquals(2, snapshot.targets.size)
        assertEquals(raw, snapshot.messages.last().text)
        assertTrue(dmrMessageText(gnss).contains("\\0"))
        val focus = dmrReportMapFocus(snapshot.locations.first())!!
        assertEquals(sms.last.sample, focus.position.sample)
        assertEquals(41.0, focus.position.latitude, 0.0)
    }
}
