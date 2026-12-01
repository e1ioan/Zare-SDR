package dev.carpathian.sdr

import dev.carpathian.sdr.core.DeviceControl
import dev.carpathian.sdr.core.GainEffect
import dev.carpathian.sdr.core.RadioConfig
import dev.carpathian.sdr.core.foxhunt.*
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE)
class FoxHuntAppTest {
    private fun mark(id: String, position: GeoPoint?, accuracy: Double?, manual: Boolean = false) =
        FoxMark(id, "h1", 145_550_000, 1_700_000_000_000, position, accuracy, manual, 271.5, true, HeadingQuality.LOW, 48.0, -61.5f, "Gain step 12", 0)

    @Test
    fun huntsRoundTripAndBadEntriesAreDroppedIndividually() {
        val hunt =
            FoxHunt(
                "h1",
                145_550_000,
                1_700_000_000_000,
                listOf(mark("a", GeoPoint(45.1, 25.2), 6.0), mark("b", null, null), mark("c", GeoPoint(45.2, 25.3), 25.0, manual = true)),
            )
        val text = FoxHuntStore.encode(listOf(hunt))
        assertEquals(listOf(hunt), FoxHuntStore.decode(text))
        val damaged = text.replace("\"quality\":\"LOW\"", "\"quality\":\"BOGUS\"")
        val decoded = FoxHuntStore.decode(damaged)
        assertEquals(1, decoded.size)
        assertTrue(decoded[0].marks.isEmpty())
        assertTrue(FoxHuntStore.decode("{\"schema\":9,\"hunts\":[]}").isEmpty())
    }

    @Test
    fun onlyUiPreferencesEnterTheConfigurationBackup() {
        assertTrue(BackupFormat.supported(FoxHuntPreferences.TONE))
        assertTrue(BackupFormat.supported(FoxHuntPreferences.NIGHT))
        assertTrue(BackupFormat.supported(FoxHuntPreferences.GUIDE_SEEN))
        assertFalse(BackupFormat.supported("fox-hunt"))
        assertFalse(BackupFormat.supported("hunts-v1"))
    }

    @Test
    fun manifestDeclaresForegroundPreciseLocationOnly() {
        val file = listOf(File("src/main/AndroidManifest.xml"), File("app/src/main/AndroidManifest.xml")).first { it.exists() }
        val doc = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }.newDocumentBuilder().parse(file)
        val android = "http://schemas.android.com/apk/res/android"
        val tools = "http://schemas.android.com/tools"
        val permissions = doc.getElementsByTagName("uses-permission")
        val declared = mutableMapOf<String, String>()
        for (i in 0 until permissions.length) {
            val e = permissions.item(i) as org.w3c.dom.Element
            declared[e.getAttributeNS(android, "name")] = e.getAttributeNS(tools, "node")
        }
        assertEquals("", declared["android.permission.ACCESS_FINE_LOCATION"])
        assertEquals("", declared["android.permission.ACCESS_COARSE_LOCATION"])
        assertEquals("remove", declared["android.permission.ACCESS_BACKGROUND_LOCATION"])
        val app = doc.getElementsByTagName("application").item(0) as org.w3c.dom.Element
        assertEquals("false", app.getAttributeNS(android, "allowBackup"))
    }

    @Test
    fun sessionPairsOnlyWithKnownHeadingsAndRestartsOnContextChange() {
        val s = FoxHuntSession()
        val ms = 1_000_000L
        s.use(FoxSweepContext(145_550_000, 1, "12|{}", 12_500, 0, "vfo:NFM"))
        for (t in 0L..2_000L step 20) s.heading(HeadingSample(t * ms, (t * 0.18) % 360, true, HeadingQuality.GOOD))
        assertTrue(s.level(1_000 * ms, -60f, pairing = true))
        assertFalse("no pairing while settling", s.level(1_020 * ms, -60f, pairing = false))
        assertFalse("beyond the heading history", s.level(5_000 * ms, -60f, pairing = true))
        assertNotNull(s.refresh())
        s.use(FoxSweepContext(145_550_000, 1, "11|{}", 12_500, 0, "vfo:NFM"))
        assertNull("gain change restarts the sweep", s.refresh())
        assertNull(s.trend.current())
        assertEquals(OverloadState.NONE, s.overload.state)
    }

    @Test
    fun samplesNewerThanTheFrameClockStayCurrent() {
        // Regression: a heading or level that arrives after the frame time was read has a small
        // negative age. Treating it as missing made the workspace flicker at sensor rate.
        val ms = 1_000_000L
        assertTrue(foxFresh(-5 * ms, 500 * ms))
        assertTrue(foxFresh(0, 500 * ms))
        assertTrue(foxFresh(500 * ms, 500 * ms))
        assertFalse(foxFresh(501 * ms, 500 * ms))
        assertFalse("a far-future timestamp is not current", foxFresh(-FOX_CLOCK_SKEW_NANOS - 1, 500 * ms))
        val s = FoxHuntSession()
        s.use(FoxSweepContext(145_550_000, 1, "12|{}", 12_500, 0, "vfo:NFM"))
        s.level(1_010 * ms, -60f, pairing = false)
        assertTrue("level 10 ms newer than the frame", s.hasLevel(1_000 * ms))
        assertTrue(s.hasLevel(1_400 * ms))
        assertFalse(s.hasLevel(1_600 * ms))
        val fix = FoxFixSample(GeoPoint(45.0, 25.0), 5.0, 0.0, 10_000 * ms, 0)
        assertTrue("fix 20 ms newer than the frame", fix.current(9_980 * ms))
        assertFalse(fix.current(10_000 * ms + 121_000 * ms))
    }

    @Test
    fun gainLabelKeepsAutoExplicit() {
        assertEquals("Auto", foxGainLabel(RadioState(running = true)))
        assertEquals("Gain step 7", foxGainLabel(RadioState(running = true, config = RadioConfig(gainIndex = 7))))
        val controls =
            listOf(
                DeviceControl.IntegerDeviceControl("rsp.lna", "LNA state", 0..9, 3, "state", gainEffect = GainEffect.REDUCES),
                DeviceControl.IntegerDeviceControl("rsp.ifgr", "IF gain reduction", 20..59, 40, "dB", gainEffect = GainEffect.REDUCES),
                DeviceControl.IntegerDeviceControl("rsp.autoif", "Auto IF gain", 0..1, 0, "", toggle = true, gainEffect = GainEffect.AUTOMATIC),
            )
        val rsp = RadioState(running = true, rfControls = controls, programmedControls = mapOf("rsp.lna" to 3, "rsp.ifgr" to 46, "rsp.autoif" to 0))
        assertEquals("LNA 3 · IF 46 dB", foxGainLabel(rsp))
        assertEquals("Auto", foxGainLabel(rsp.copy(programmedControls = rsp.programmedControls + ("rsp.autoif" to 1))))
        assertEquals(HeadingQuality.GOOD, headingQuality(3, 10.0))
        assertEquals(HeadingQuality.LOW, headingQuality(3, 25.0))
        assertEquals(HeadingQuality.UNRELIABLE, headingQuality(1, null))
    }
}
