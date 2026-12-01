package dev.carpathian.sdr

import dev.carpathian.sdr.core.SignalColors
import dev.carpathian.sdr.core.WaterfallPalette
import dev.carpathian.sdr.core.satellite.LookAngle
import java.time.Instant
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class SatelliteMarkerTest {
    @Test
    fun onlyTheActualCurrentPositionGetsTheCurrentMarkerRole() {
        val a = LookAngle(Instant.EPOCH, 0.0, 20.0, 1000.0, 1.0, 40.0, -8.0)
        val b = a.copy(time = Instant.EPOCH.plusSeconds(10), latitudeDeg = 41.0)
        val current = a.copy(latitudeDeg = 40.5)
        val raw = JSONObject(satelliteTrackGeoJson(listOf(a, b), current)).getJSONArray("features")
        val features = List(raw.length()) { raw.getJSONObject(it) }
        val dots = features.filter { it.getJSONObject("geometry").getString("type") == "Point" }
        assertEquals(2, dots.count { it.getJSONObject("properties").getString("role") == "trace" })
        val now = dots.single { it.getJSONObject("properties").getString("role") == "current" }
        assertEquals(
            40.5,
            now.getJSONObject("geometry").getJSONArray("coordinates").getDouble(1),
            0.0,
        )
        for (color in SpectrumTrace.entries) assertNotEquals(
            color.argb,
            SignalColors(color.argb, WaterfallPalette.COOL_BLUE).markerArgb,
        )
    }
}
