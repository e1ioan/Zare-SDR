package dev.carpathian.sdr

import dev.carpathian.sdr.core.decoders.*
import dev.carpathian.sdr.core.decoders.aprs.*
import dev.carpathian.sdr.core.decoders.ax25.Ax25Frame
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class ReceivedMapFocusTest {
    private fun packet(
        position: AprsReport? = AprsReport.Position(41.1, -8.6, '/', '>', "Porto"),
        sample: Long = 1000,
    ): AprsEvent.Packet {
        val wire =
            "82a0a4a64040e0ae846882a0a4f2ae92888a6240e2ae92888a64406303f021343930332e35304e2f30373230312e3735573e506f72746f2074657374207e7e7e7e7ec26f"
        val frame = Ax25Frame.parse(wire.chunked(2).map { it.toInt(16).toByte() }.toByteArray())!!
        return AprsEvent.Packet(PacketClock("recording", "segment", 48000), sample, frame, position)
    }

    @Test
    fun packetMapActionKeepsThatPacketsOwnCoordinatesAfterStationMoves() {
        val old = packet()
        val later = packet(AprsReport.Position(41.8, -8.9, '/', '>', "moved"), 9000)
        val station = receivedTargets(listOf(old, later).map(::AprsPacketReport)).single()
        val selection = packetMapFocus(old)!!
        assertEquals(41.1, selection.position.latitude, 0.0)
        assertEquals(1000L, selection.position.sample)
        assertEquals(41.8, stationMapFocus(station)!!.position.latitude, 0.0)
        val json = JSONObject(focusGeoJson(selection)).getJSONArray("features").getJSONObject(0)
        val coords = json.getJSONObject("geometry").getJSONArray("coordinates")
        assertEquals(-8.6, coords.getDouble(0), 0.0)
        assertEquals(41.1, coords.getDouble(1), 0.0)
        assertEquals(selection.id, json.getJSONObject("properties").getString("id"))
    }

    @Test
    fun stationActionUsesLastPositionClockRatherThanLaterStatusClock() {
        val pos = packet()
        val status = packet(AprsReport.Status("still here"), 9000)
        val station = receivedTargets(listOf(pos, status).map(::AprsPacketReport)).single()
        val selection = stationMapFocus(station)!!
        assertEquals(1000L, selection.position.sample)
        assertEquals(9000L, station.lastReport.observedSample)
        assertNull(packetMapFocus(status))
    }

    @Test
    fun noPositionOrUnsupportedDataNeverCreatesAMapSelection() {
        val status = packet(AprsReport.Status("hello"))
        assertNull(packetMapFocus(status))
        assertNull(packetMapFocus(packet(AprsReport.Unsupported(96))))
        val station = receivedTargets(listOf(AprsPacketReport(status))).single()
        assertNull(stationMapFocus(station))
        assertEquals(0, JSONObject(focusGeoJson(null)).getJSONArray("features").length())
    }

    @Test
    fun sourceQualifiedLabelsAndLocalBitmapDoNotDependOnOnlineGlyphs() {
        val target = receivedTargets(listOf(AprsPacketReport(packet()))).single()
        val props =
            JSONObject(targetGeoJson(listOf(target), false))
                .getJSONArray("features")
                .getJSONObject(0)
                .getJSONObject("properties")
        assertEquals("WB4APR-9", props.getString("name"))
        assertTrue(props.getString("labelIcon").contains(target.id))
        val bitmap = mapLabelBitmap(target.name, 2f)
        assertTrue(bitmap.width > 0 && bitmap.height > 0)
        assertEquals(320, bitmap.density)
    }

    private fun properties(json: String) =
        JSONObject(json).getJSONArray("features").getJSONObject(0).getJSONObject("properties")

    @Test
    fun targetKindSurvivesMissingCourseFocusSelectionAndRestore() {
        val base = receivedTargets(listOf(AprsPacketReport(packet()))).single()
        for (kind in ReceivedKind.entries) {
            val t =
                base.copy(
                    kind = kind,
                    protocol = if (kind == ReceivedKind.AIRCRAFT) "adsb" else base.protocol,
                )
            val live = properties(targetGeoJson(listOf(t), false))
            assertEquals("received-kind-${kind.name}", live.getString("entityIcon"))
            assertFalse(live.getBoolean("oriented"))
            val f = stationMapFocus(t)!!
            val restored = restoreDecoderFocus(saveDecoderFocus(f))
            assertEquals(f, restored)
            val historical = properties(focusGeoJson(restored))
            assertEquals(live.getString("entityIcon"), historical.getString("entityIcon"))
            assertTrue(historical.getBoolean("showIcon"))
            assertFalse(properties(focusGeoJson(f, listOf(t))).getBoolean("showIcon"))
        }
    }

    @Test
    fun movingAircraftAndAisCourseRotateTheirNorthFacingGlyph() {
        val base = receivedTargets(listOf(AprsPacketReport(packet()))).single()
        val start = base.position!!
        val next =
            start.copy(
                latitude = start.latitude - .01,
                sample = start.sample + start.source.sampleRate,
            )
        val plane =
            base.copy(
                kind = ReceivedKind.AIRCRAFT,
                protocol = "adsb",
                position = next,
                trail = listOf(start, next),
            )
        val props = properties(targetGeoJson(listOf(plane), false))
        assertTrue(props.getBoolean("oriented"))
        assertEquals(180.0, props.getDouble("rotation"), .01)
        val focus = restoreDecoderFocus(saveDecoderFocus(stationMapFocus(plane)!!))
        assertEquals(180.0, properties(focusGeoJson(focus)).getDouble("rotation"), .01)
        for (kind in listOf(ReceivedKind.VESSEL, ReceivedKind.SAR_AIRCRAFT)) {
            val marine = plane.copy(protocol = "ais", kind = kind, positionCourseDegrees = 234.5)
            val symbol = properties(targetGeoJson(listOf(marine), false))
            assertEquals("received-kind-${kind.name}", symbol.getString("entityIcon"))
            assertEquals(234.5, symbol.getDouble("rotation"), .01)
        }
    }

    @Test
    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    fun markerBitmapsHaveVisibleDistinctSilhouettes() {
        val colors =
            ReceivedKind.entries.associateWith { kind ->
                val icon = entityBitmap(kind, 2f)
                assertEquals(64, icon.width)
                assertEquals(320, icon.density)
                IntArray(icon.width * icon.height).also {
                    icon.getPixels(it, 0, icon.width, 0, 0, icon.width, icon.height)
                    assertTrue("$kind empty", it.count { pixel -> pixel ushr 24 > 128 } > 120)
                    assertEquals(0, it.first())
                }
            }
        val plane = colors.getValue(ReceivedKind.AIRCRAFT)
        val ship = colors.getValue(ReceivedKind.VESSEL)
        assertTrue(plane[37 * 64 + 8] ushr 24 > 128)
        assertEquals(0, ship[37 * 64 + 8])
        assertFalse(colors.getValue(ReceivedKind.SONDE).contentEquals(ship))
    }

    @Test
    fun legacyAircraftSelectionRestoresItsKindWhenItPredatesSavedMarkerMetadata() {
        val f = packetMapFocus(packet())!!.copy(id = "adsb:frame:rx:seg:1000")
        assertEquals(ReceivedKind.AIRCRAFT, restoreDecoderFocus(saveDecoderFocus(f).take(16)).kind)
    }
}
