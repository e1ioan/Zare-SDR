package dev.carpathian.sdr

import dev.carpathian.sdr.core.decoders.*
import dev.carpathian.sdr.core.decoders.ism.*
import java.io.File
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class IsmIntegrationTest {
    private fun report(tick: Long, name: String = "nexus"): IsmPacketReport {
        val p =
            File("../core/src/test/resources/decoders/ism/vectors.tsv")
                .readLines()
                .single { it.startsWith("$name\t") }
                .split('\t')
        val family = if (name == "nexus") IsmFamily.NEXUS else IsmFamily.FINE_OFFSET
        val bits =
            IsmBits(p[2].chunked(2).map { it.toInt(16).toByte() }.toByteArray(), p[1].toInt())
        val reading = IsmProtocol.decode(family, List(p[3].toInt()) { bits }).single()
        return IsmPacketReport(
            IsmEvent.Reading(IqClock("test", "0", 1024000, 433920000), tick, tick * 2, reading)
        )
    }

    @Test
    fun stateIsIndependentFromRawHistoryAndNeverProducesInventedMapPositions() {
        val repo = ReceivedTargetRepository()
        repeat(140) { repo.event("ism", PacketOutput.Data(report(it * 100L))) }
        repo.publish()
        assertTrue(repo.state.value.isEmpty())
        val sensor = repo.sensors.value.single()
        assertEquals(140L, sensor.observations)
        assertEquals(64, sensor.history.size)
        assertNull(reportMapFocus(report(100)))
        repo.event("ism", PacketOutput.Gap("loss"))
        repo.publish()
        assertTrue(repo.sensors.value.single().history.isEmpty())
        assertEquals(sensor.temperatureCelsius, repo.sensors.value.single().temperatureCelsius)
        repo.clear("ism")
        assertTrue(repo.sensors.value.isEmpty())
    }

    @Test
    fun structuredExportDistinguishesUncheckedRepeatsAndUnknownFields() {
        val nexus = reportJson(report(100))
        assertEquals("REPEATED_NO_CHECKSUM", nexus.getString("integrity"))
        assertEquals("complex IQ", nexus.getString("sampleUnit"))
        assertFalse(nexus.has("latitude"))
        assertEquals(36, nexus.getInt("bitCount"))
        assertTrue(reportText(report(100)).contains("no checksum"))
        val wh2 = reportJson(report(100, "wh2"))
        assertTrue(wh2.isNull("batteryOk"))
        assertTrue(wh2.isNull("channel"))
        assertEquals("CRC8", wh2.getString("integrity"))
    }
}
