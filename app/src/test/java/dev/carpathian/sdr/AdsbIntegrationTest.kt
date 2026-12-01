package dev.carpathian.sdr

import dev.carpathian.sdr.core.decoders.*
import dev.carpathian.sdr.core.decoders.adsb.*
import java.io.File
import org.junit.Assert.*
import org.junit.Test

class AdsbIntegrationTest {
    private fun frame(index: Int, tick: Long): AdsbPacketReport {
        val hex = File("../core/src/test/resources/decoders/adsb/published.hex").readLines()[index]
        val decoded = ModeSParser().parse(ModeSFrame.fromHex(hex), tick, 2048000)!!
        return AdsbPacketReport(
            AdsbEvent.Frame(IqClock("test", "one", 2048000, 1090000000), tick, tick, decoded)
        )
    }

    @Test
    fun pairingAndGapUseAcceptedStreamIndependentlyOfRawHistory() {
        val r = ReceivedTargetRepository()
        r.event("adsb", PacketOutput.Data(frame(1, 1000)))
        r.event("adsb", PacketOutput.Gap("loss"))
        r.event("adsb", PacketOutput.Data(frame(2, 2000)))
        r.publish()
        assertNull(r.state.value.single().position)
        val closing = frame(1, 3000)
        r.event("adsb", PacketOutput.Data(closing))
        r.publish()
        val target = r.state.value.single()
        assertNotNull(target.position)
        assertEquals("adsb:icao:40621D", target.id)
        val selected = r.enriched(closing) as AdsbPacketReport
        assertNotNull(selected.resolvedPosition)
        assertEquals(3000L, selected.resolvedPosition!!.sample)
        // The table's position clock is independent from later non-position state.
        assertEquals(3000L, target.position!!.sample)
        r.event("adsb", PacketOutput.Gap("retune"))
        r.publish()
        assertNotNull(r.state.value.single().position)
        assertTrue(r.state.value.single().trail.isEmpty())
    }

    @Test
    fun profileOnlyAcceptsActualSupportedIq() {
        val d = AdsbIqDecoder()
        assertTrue(d.accepts(2048000, 1090000000))
        assertFalse(d.accepts(1024000, 1090000000))
        assertFalse(d.accepts(2048000, 162000000))
    }
}
