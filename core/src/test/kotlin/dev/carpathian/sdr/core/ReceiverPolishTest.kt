package dev.carpathian.sdr.core

import kotlin.test.*

class ReceiverPolishTest {
    @Test
    fun rdsRequiresBroadcastFmAndWidebandDemodulation() {
        for (hz in listOf(87_500_000L, 100_000_000L, 108_000_000L)) assertTrue(
            RdsAvailability.accepts(hz, DemodMode.WFM)
        )
        for (hz in listOf(87_499_999L, 108_000_001L, 144_800_000L, 437_625_000L)) assertFalse(
            RdsAvailability.accepts(hz, DemodMode.WFM)
        )
        for (mode in DemodMode.entries.filter { it != DemodMode.WFM }) assertFalse(
            RdsAvailability.accepts(100_000_000L, mode)
        )
    }

    @Test
    fun importedTitlesHideStoragePrefixAndKeepCustomEdits() {
        val path = "audio/Imported-20261101-123456-a1b2c3d4-My recording.wav"
        val generated = path.substringAfterLast('/').substringBeforeLast('.')
        assertEquals("My recording", RecordingTitles.display(generated, path))
        assertEquals("My custom title", RecordingTitles.display("My custom title", path))
        assertEquals("Robot36 test", RecordingTitles.fromFilename("Robot36 test.wav"))
        assertEquals("My recording.wav", RecordingTitles.exportName("My recording", "wav"))
        assertEquals("My recording", WavPlaybackState(path = path).name)
    }

    @Test
    fun satellitesRestoreAndRetainNavigationHistory() {
        assertEquals(listOf("Satellites"), ScreenHistory.sanitize(listOf("Satellites")))
        assertEquals(
            listOf("Radio", "Satellites", "Channels"),
            ScreenHistory.sanitize(listOf("Radio", "Satellites", "Channels")),
        )
        assertEquals(listOf("Radio"), ScreenHistory.back(listOf("Radio", "Satellites")))
        assertEquals(listOf("Radio", "Satellites"), ScreenHistory.push(listOf("Radio"), "Satellites"))
    }
}
