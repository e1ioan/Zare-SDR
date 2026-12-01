package dev.carpathian.sdr.core

import kotlin.test.*
import org.junit.Test

class ChannelTest {
    private val current =
        StationPreset(
            "current",
            "Current",
            RadioConfig(97400000, 2048000, 4),
            ReceiverSettings(DemodMode.AM, 25000, true, -44, 16000, false, 3200),
            .8f,
            true,
            4f,
            -87f,
            false,
            500,
            true,
        )
    private val a =
        Channel("a", "Știri Porto", 437625000, DemodMode.NFM, 12500, notes = "UMKA downlink")

    @Test
    fun searchMatchesNameNotesAndHzOrMhzPrefixes() {
        listOf("STIRI", "porto", "downlink", "437", "437.625", "437,625", "437625000", "437 umka")
            .forEach { assertTrue(a.matches(it), it) }
        assertFalse(a.matches("438"))
        assertFalse(a.matches("porto absent"))
    }

    @Test
    fun allAndFavoritesAreFrequencySortedAndUnzonedVisible() {
        val b = a.copy(id = "b", freqHz = 97400000, favorite = true)
        val catalog = ChannelCatalog(listOf(a, b))
        assertEquals(listOf(b, a), catalog.visible(null))
        assertEquals(listOf(b), catalog.visible("favorites"))
    }

    @Test
    fun zonesAreOrderedPointersAndShareOneChannel() {
        val b = a.copy(id = "b")
        val catalog =
            ChannelCatalog(
                listOf(a, b),
                listOf(ChannelZone("x", "One", 0), ChannelZone("y", "Two", 1)),
                listOf(ZoneLink("x", "b", 0), ZoneLink("x", "a", 1), ZoneLink("y", "a", 0)),
            )
        assertEquals(listOf(b, a), catalog.visible("x"))
        assertEquals(listOf(a), catalog.visible("y"))
        assertEquals(setOf("x", "y"), catalog.zoneIds("a"))
        assertEquals(listOf(a), catalog.visible("x", "437 umka").filter { it.id == "a" })
    }

    @Test
    fun nullableAdvancedUsesCurrentAndModeBandwidthAreExplicit() {
        val recalled = a.resolve(current)
        assertEquals(437625000L, recalled.radio.frequencyHz)
        assertEquals(2048000, recalled.radio.sampleRate)
        assertEquals(4, recalled.radio.gainIndex)
        assertEquals(DemodMode.NFM, recalled.receiver.mode)
        assertEquals(12500, recalled.receiver.bandwidthHz)
        assertTrue(recalled.receiver.squelchEnabled)
        assertEquals(-44, recalled.receiver.squelchDbfs)
        assertFalse(recalled.receiver.amAgc)
        assertEquals(current.zoom, recalled.zoom)
        assertEquals(current.volume, recalled.volume)
    }

    @Test
    fun explicitAutoGainOffSquelchAndRateOverrideCurrent() {
        val p =
            a.copy(gainIndex = -1, squelchDbfs = -120, sampleRate = 1024000, agc = true)
                .resolve(current)
        assertNull(p.radio.gainIndex)
        assertFalse(p.receiver.squelchEnabled)
        assertTrue(p.receiver.amAgc)
        assertEquals(1024000, p.radio.sampleRate)
    }

    @Test
    fun migrationPreservesEveryLegacySettingAndIdentity() {
        assertEquals(
            current,
            Channel.from(current)
                .resolve(
                    current.copy(
                        radio = RadioConfig(100000000),
                        receiver = ReceiverSettings.DEFAULT,
                        volume = .2f,
                        zoom = 1f,
                    )
                ),
        )
    }

    @Test
    fun validEmptyLegacyListDoesNotResurrectOldBookmarks() {
        assertTrue(
            LegacyChannelMigration.read(StationPresets.encode(emptyList()), setOf("97400000"))
                .stations
                .isEmpty()
        )
        val recovered = LegacyChannelMigration.read("damaged", setOf("97400000", "invalid", "1"))
        assertEquals(listOf(97400000L), recovered.stations.map { it.radio.frequencyHz })
        assertNotNull(recovered.warning)
        assertNull(LegacyChannelMigration.read(null, setOf("97400000")).warning)
    }

    @Test
    fun validationRejectsBadZonesAndUnsupportedDspWidths() {
        listOf("", "  ", "All", "Favorites", "foo;bar", "foo\nbar").forEach {
            assertFails { validZoneName(it) }
        }
        assertEquals("Satellites", validZoneName(" Satellites "))
        assertEquals(zoneKey("Știri"), zoneKey("ȘTIRI"))
        assertFails { a.copy(bandwidthHz = 15000).resolve(current) }
        assertFails { a.copy(squelchDbfs = -15) }
        assertFails { a.copy(freqHz = 1) }
    }

    @Test
    fun channelZoomRestoresIndependentlyOfCurrentAndLegacyFallbackRemains() {
        assertEquals(6f, a.copy(zoom = 6f).resolve(current).zoom)
        assertEquals(current.zoom, a.resolve(current).zoom)
        assertFails { a.copy(zoom = 0f) }
        assertFails { a.copy(zoom = Float.NaN) }
        assertEquals(
            current.zoom,
            Channel.from(current).copy(zoom = null).resolve(current.copy(zoom = 1f)).zoom,
        )
    }

    @Test
    fun channelNameResolutionDoesNotShowAStaleOrAmbiguousStation() {
        val other = a.copy(id = "other", name = "Other")
        val catalog = ChannelCatalog(listOf(a, other))
        assertEquals(other, catalog.tunedChannel(other.id, a.freqHz, a.mode))
        assertNull(catalog.tunedChannel(null, a.freqHz, a.mode))
        assertNull(catalog.tunedChannel(a.id, a.freqHz + 1, a.mode))
        assertNull(catalog.tunedChannel(a.id, a.freqHz, DemodMode.AM))
        assertEquals(a, ChannelCatalog(listOf(a)).tunedChannel(null, a.freqHz, a.mode))
    }
}
