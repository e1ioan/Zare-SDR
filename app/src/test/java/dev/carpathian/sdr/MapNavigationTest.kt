package dev.carpathian.sdr

import android.location.Address
import dev.carpathian.sdr.core.satellite.Observer
import java.util.Locale
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class MapNavigationTest {
    @Test
    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    fun localMapSpritesHaveWingsAndAnOptionalNorthPointer() {
        val satellite = satelliteMapIcon(2f, android.graphics.Color.YELLOW)
        assertEquals(320, satellite.density)
        assertEquals(64, satellite.width)
        assertEquals(android.graphics.Color.YELLOW, satellite.getPixel(32, 32))
        // Solar arrays lie on opposite sides of the tilted body.
        assertTrue(satellite.getPixel(14, 42) ushr 24 > 128)
        assertTrue(satellite.getPixel(49, 21) ushr 24 > 128)
        val directional = phoneMapIcon(2f, true)
        val plain = phoneMapIcon(2f, false)
        assertEquals(plain.getPixel(32, 32), directional.getPixel(32, 32))
        assertTrue(directional.getPixel(32, 10) ushr 24 > 128)
        assertEquals(0, plain.getPixel(32, 10))
    }

    @Test
    fun initialPhoneCenterOnlyOnceAndExplicitMoveWinsEvenBeforeFirstFix() {
        val camera = MapInitialCamera()
        assertTrue(camera.centerIfPending())
        assertFalse(camera.centerIfPending())
        val panned = MapInitialCamera()
        panned.userMoved()
        assertFalse(panned.centerIfPending())
        panned.requestCenter()
        assertTrue(panned.centerIfPending())
        panned.requestCenter()
        panned.userMoved()
        assertFalse(panned.centerIfPending())
    }

    @Test
    fun phoneAndLandmarkNeverBecomeSatelliteOrDecoderTargets() {
        assertTrue(phoneFeature(null, 75).features().isNullOrEmpty())
        val site = Observer(41.0, -8.5)
        val phone = phoneFeature(site, 97).features()!!.single()
        assertEquals("phone-direction", phone.getStringProperty("icon"))
        assertEquals(97, phone.getNumberProperty("rotation").toInt())
        assertEquals(
            "phone-position",
            phoneFeature(site, null).features()!!.single().getStringProperty("icon"),
        )
        assertEquals(-8.5, (phone.geometry() as org.maplibre.geojson.Point).longitude(), 0.0)
        val features =
            JSONObject(satelliteTrackGeoJson(emptyList(), null, 41.0 to -8.0))
                .getJSONArray("features")
        assertEquals(1, features.length())
        assertEquals(
            "landmark",
            features.getJSONObject(0).getJSONObject("properties").getString("role"),
        )
    }

    @Test
    fun decimalInputIsLocalAndValidatesBoundaries() {
        assertEquals(-8.612, landmarkCoordinates(" 41.145 , -8.612 ")!!.longitude, 0.0)
        assertEquals(-90.0, landmarkCoordinates("-90;180")!!.latitude, 0.0)
        assertNull(landmarkCoordinates("Torre dos Clérigos, Porto"))
        assertThrows(IllegalArgumentException::class.java) { landmarkCoordinates("91, 10") }
        assertThrows(IllegalArgumentException::class.java) { landmarkCoordinates("0,-181") }
    }

    @Test
    fun noGeocoderCallsInEitherOfflineMode() {
        for (mode in listOf(BasemapMode.OFFLINE, BasemapMode.NONE)) {
            assertThrows(IllegalArgumentException::class.java) {
                runBlocking { searchLandmarkNames("Tower", null, mode) { error("Network lookup") } }
            }
        }
    }

    @Test
    fun nameResultsSortedLocallyNearObserverAndDuplicatesRemoved() = runBlocking {
        fun place(name: String, lat: Double) =
            Address(Locale.US).apply {
                featureName = name
                latitude = lat
                longitude = -8.61
            }
        val results =
            searchLandmarkNames("Tower", Observer(41.15, -8.61), BasemapMode.ONLINE) { text ->
                assertEquals("Tower", text)
                listOf(
                    place("Far", 35.5),
                    place("Near", 41.14),
                    place("Duplicate", 41.14),
                    Address(Locale.US),
                )
            }
        assertEquals(listOf("Near", "Far"), results.map { it.label })
    }
}
