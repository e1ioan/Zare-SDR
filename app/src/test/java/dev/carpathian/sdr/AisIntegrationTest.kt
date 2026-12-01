package dev.carpathian.sdr

import dev.carpathian.sdr.core.decoders.*
import dev.carpathian.sdr.core.decoders.ais.*
import java.io.File
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class AisIntegrationTest {
    private fun messages(): List<AisMessage> =
        File("../core/src/test/resources/decoders/ais/expected-wire.tsv").readLines().map { line ->
            val hex = line.substringAfter('\t')
            AisMessage.fromWire(hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray())!!
        }

    private fun event(
        message: AisMessage,
        tick: Long = 1000,
        source: String = "live",
    ): AisPacketReport {
        val clock = AisIqSource(source, "one", 1024000, 162000000)
        return AisPacketReport(
            AisEvent.Message(
                clock,
                AisChannel.A,
                tick,
                tick * 2 - 3,
                message,
                AisParser.parse(message),
            )
        )
    }

    @Test
    fun vesselIdentityAndPositionSurviveRawHistoryTurnoverWithoutRefreshingAge() {
        val m = messages()
        val dynamic = event(m.first { it.type == 1 })
        val identity = event(m.first { it.type == 5 }, 2000)
        val store = ReceivedTargetRepository()
        store.sync("ais", listOf(dynamic, identity))
        val first = store.state.value.single()
        assertNotNull(first.position)
        assertEquals((identity.event.report as AisReport.Static).name, first.name)
        val newer =
            List(300) {
                identity.copy(event = identity.event.copy(observedSample = 3000 + it.toLong()))
            }
        store.sync("ais", newer.takeLast(256))
        val last = store.state.value.single()
        assertEquals(first.name, last.name)
        assertEquals(1000L, last.position!!.sample)
        assertEquals(ReceivedKind.VESSEL, last.kind)
        assertEquals(1, last.trail.size)
        store.clear("ais")
        assertTrue(store.state.value.isEmpty())
    }

    @Test
    fun aisSelectionKeepsExactMessagePositionAndExportsComplexAndHalfTickClocks() {
        val r = event(messages().first { it.type == 1 })
        val old = reportMapFocus(r)!!
        val moved =
            r.copy(
                event =
                    r.event.copy(
                        observedSample = 9000,
                        report =
                            (r.event.report as AisReport.Dynamic).copy(
                                position = AisPosition(41.2, -8.8)
                            ),
                    )
            )
        val store = ReceivedTargetRepository()
        store.sync("ais", listOf(r, moved))
        assertEquals(9000L, stationMapFocus(store.state.value.single())!!.position.sample)
        assertEquals(1000L, old.position.sample)
        val json = reportJson(r)
        assertEquals("complex IQ", json.getString("sampleUnit"))
        assertEquals(1024000, json.getInt("sampleRate"))
        assertEquals(1997L, json.getLong("signalSampleTwice"))
        assertTrue(json.isNull("utcMillis"))
        assertTrue(json.getJSONArray("nmea").getString(0).startsWith("!AIVDM"))
        assertEquals(r.event.message.mmsi, json.getInt("mmsi"))
    }

    @Test
    fun sameMmsiAcrossSourcesHasIndependentPositionAndIdentityNamespaces() {
        val message = messages().first { it.type == 1 }
        val a = event(message)
        val b = event(message, 2000, "file")
        val store = ReceivedTargetRepository()
        store.sync("ais", listOf(a, b))
        assertEquals(2, store.state.value.size)
        assertNotEquals(store.state.value[0].id, store.state.value[1].id)
        assertTrue(store.state.value.all { it.position!!.source.sampleRate == 1024000 })
    }
}
