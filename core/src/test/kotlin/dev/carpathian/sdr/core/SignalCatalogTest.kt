package dev.carpathian.sdr.core

import dev.carpathian.sdr.core.signalid.*
import java.io.ByteArrayInputStream
import kotlin.test.*

class SignalCatalogTest {
    private val document =
        """
        {"format":"zare-signal-catalog","version":1,"title":"Sample references","revision":"1",
         "entries":[
           {"id":"match","name":"Example 2-FSK","modulation":"2FSK","bandwidthHz":[6000,9000],"symbolRateBd":1200,"frequenciesHz":[[430000000,440000000]],"repeatMs":100},
           {"id":"different","name":"Wrong rate","modulation":"2FSK","bandwidthHz":[6000,9000],"symbolRateBd":2400},
           {"id":"other-band","name":"Similar waveform","modulation":"2FSK","bandwidthHz":[6000,9000],"symbolRateBd":1200},
           {"id":"wrong-width","name":"Wide mode","bandwidthHz":[30000,40000],"frequenciesHz":[[430000000,440000000]]},
           {"id":"hint","name":"Frequency alone","modulation":"CSS","frequenciesHz":[[430000000,440000000]]}
         ]}
    """
            .trimIndent()

    private fun read(text: String = document) = SignalCatalogFile.parse(text.encodeToByteArray())

    private fun observed() =
        SignalFeatureMeter(0.0, 7500.0)
            .finish()
            .copy(
                family = "repeating two-level FSK-like bursts",
                count = 4,
                repeating = true,
                baud = 1210.0,
                occupiedHz = 7100.0,
                spacingMs = 101.0,
            )

    @Test
    fun ranksMeasuredEvidenceAndNeverUsesChosenWidthAsMeasurement() {
        val db = read()
        assertEquals(5, db.entries.size)
        val f = observed()
        val hits = SignalCatalogMatcher.match(db, f, 433_000_000, 1_024_000, 15000)
        assertEquals(listOf("match", "other-band"), hits.map { it.entry.id })
        assertTrue("estimated symbol rate" in hits.first().evidence)
        assertTrue("frequency context" in hits.first().evidence)
        val missing =
            f.copy(
                family = "continuous signal",
                baud = null,
                occupiedHz = null,
                repeating = false,
                spacingMs = null,
            )
        assertTrue(SignalCatalogMatcher.match(db, missing, 433_000_000, 1_024_000, 7000).isEmpty())
        assertTrue(
            SignalCatalogMatcher.match(db, f.copy(count = 0), 433_000_000, 1_024_000, 15000)
                .isEmpty()
        )
        assertEquals(1, SignalCatalogMatcher.match(db, f, 433_000_000, 1_024_000, 15000, 1).size)
    }

    @Test
    fun rejectsBadVersionsDuplicatesRangesTrailingAndCoercedValues() {
        for (bad in
            listOf(
                document.replace("\"version\":1", "\"version\":2"),
                document.replace("\"version\":1", "\"version\":\"1\""),
                document.replace("\"id\":\"different\"", "\"id\":\"match\""),
                document.replace("[6000,9000]", "[9000,6000]"),
                document.replace("1200,", "1e309,"),
                document.replace("\"revision\":\"1\"", "\"revision\":\"1\",\"revision\":\"2\""),
                document + "{}",
            )) assertFails { read(bad) }
        assertFails { SignalCatalogFile.parse(byteArrayOf(0xff.toByte())) }
        assertFails {
            SignalCatalogFile.readBytes(
                ByteArrayInputStream(ByteArray(SignalCatalogFile.MAX_BYTES + 1))
            )
        }
    }

    @Test
    fun narrowUnresolvedBandwidthDoesNotTurnIntoAMatch() {
        val narrow =
            read(
                """{"format":"zare-signal-catalog","version":1,"title":"Narrow","revision":"1","entries":[{"id":"n","name":"Narrow","bandwidthHz":[40,60],"frequenciesHz":[[7000000,7100000]]}]}"""
            )
        val f =
            observed()
                .copy(
                    family = "continuous signal",
                    baud = null,
                    occupiedHz = 500.0,
                    repeating = false,
                    spacingMs = null,
                )
        assertTrue(SignalCatalogMatcher.match(narrow, f, 7_050_000, 1_024_000, 2500).isEmpty())
    }
}
