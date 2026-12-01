package dev.carpathian.sdr

import dev.carpathian.sdr.core.decoders.*
import dev.carpathian.sdr.core.decoders.rs41.*
import java.io.File
import org.junit.Assert.*
import org.junit.Test

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [28])
class Rs41IntegrationTest {
    private fun report(tick: Long, variant: String? = null): Rs41PacketReport {
        val dir = File("../core/src/test/resources/decoders/rs41")
        val hex =
            if (variant == null) File(dir, "published.hex").readLines().first()
            else
                File(dir, "variants.tsv")
                    .readLines()
                    .single { it.startsWith("$variant\t") }
                    .substringAfter('\t')
        val frame =
            Rs41Protocol.decode(hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray())!!
        return Rs41PacketReport(
            Rs41Event.Frame(IqClock("test", "one", 1024000, 402000000), tick, tick * 2, frame)
        )
    }

    @Test
    fun retainedSondeAndExactPacketPositionSurviveStatusAndHistoryTurnover() {
        val repo = ReceivedTargetRepository()
        val first = report(100)
        repo.event("rs41", PacketOutput.Data(first))
        repo.publish()
        val focus = reportMapFocus(first)!!
        val target = repo.state.value.single()
        assertEquals(ReceivedKind.SONDE, target.kind)
        assertEquals("rs41:K1930293", target.id)
        repeat(120) { repo.event("rs41", PacketOutput.Data(report(200L + it, "bad-position-crc"))) }
        repo.publish()
        val updated = repo.state.value.single()
        assertEquals(100L, updated.position!!.sample)
        assertEquals(319L, updated.sonde!!.lastHeard.sample)
        assertNull(reportMapFocus(report(400, "bad-position-crc")))
        assertEquals(focus, reportMapFocus(first))
        assertTrue(reportText(first).contains("ellipsoid"))
        repo.event("rs41", PacketOutput.Gap("loss"))
        repo.publish()
        assertTrue(repo.state.value.single().trail.isEmpty())
        assertNotNull(repo.state.value.single().position)
        repo.clear("rs41")
        assertTrue(repo.state.value.isEmpty())
    }

    @Test
    fun exportUsesIqClocksAndExplicitGpsUnits() {
        val json = reportJson(report(100))
        assertEquals("complex IQ", json.getString("sampleUnit"))
        assertTrue(json.has("ellipsoidAltitudeMetres"))
        assertTrue(json.has("gpsWeek"))
        assertFalse(json.has("temperature"))
    }
}
