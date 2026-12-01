package dev.carpathian.sdr.core

import java.util.Locale
import kotlin.test.*
import org.junit.Test

class ChannelCsvTest {
    private val header = "Name,Frequency_Hz,Mode,Bandwidth_Hz,Zones,Notes\r\n"

    private fun parse(rows: String) = ChannelCsv.decode((header + rows).toByteArray())

    private val channel =
        Channel(
            "a",
            "Știri, \"Porto\"",
            437625000,
            DemodMode.NFM,
            12500,
            "Line one\r\nLine two, quoted \"text\"",
        )

    @Test
    fun nativeRoundTripQuotingUnicodeAndMultipleZones() {
        val catalog =
            ChannelCatalog(
                listOf(channel),
                listOf(ChannelZone("x", "Satellites", 0), ChannelZone("y", "Cubesats", 1)),
                listOf(ZoneLink("x", "a", 0), ZoneLink("y", "a", 0)),
            )
        val bytes = ChannelCsv.encode(listOf(channel), catalog)
        val doc = ChannelCsv.decode(bytes)
        assertEquals("Zare", doc.format)
        assertTrue(doc.issues.isEmpty())
        val row = doc.rows.single()
        assertEquals(channel.name, row.name)
        assertEquals(channel.notes, row.notes)
        assertEquals(channel.freqHz, row.freqHz)
        assertEquals(setOf("Satellites", "Cubesats"), row.zones.toSet())
        assertTrue(String(bytes).contains(",437625000,"))
    }

    @Test
    fun integerHzDoesNotDependOnLocale() {
        val previous = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag("pt-PT"))
            assertEquals(437625000L, parse("UMKA,437625000,NFM,12500,,").rows.single().freqHz)
        } finally {
            Locale.setDefault(previous)
        }
        assertEquals(1, parse("UMKA,\"437,625\",NFM,12500,,").issues.size)
        assertEquals(1, parse("UMKA,4.37625E8,NFM,12500,,").issues.size)
    }

    @Test
    fun bomReorderedHeadersAndEmptyFinalFields() {
        val doc =
            ChannelCsv.decode(
                "\uFEFFMode,Notes,Zones,Bandwidth_Hz,Frequency_Hz,Name\nWFM,,,200000,97400000,Radio\n"
                    .toByteArray()
            )
        assertEquals(97400000L, doc.rows.single().freqHz)
        assertEquals("", doc.rows.single().notes)
        assertEquals(0, ChannelCsv.decode(header.toByteArray()).total)
    }

    @Test
    fun chirpMapsReceiveMHzAndFmModes() {
        val doc =
            ChannelCsv.decode(
                ("Location,Name,Frequency,Duplex,Offset,Mode,Comment\n" +
                        "1,Wide,145.600000,-,0.600000,FM,Repeater\n2,Narrow,446.006250,,,NFM,PMR\n3,Air,118.100000,,,AM,Voice\n4,Digital,438.000000,,,DMR,Unsupported\n")
                    .toByteArray()
            )
        assertEquals("CHIRP", doc.format)
        assertEquals(3, doc.rows.size)
        assertEquals(1, doc.issues.size)
        assertEquals(145600000L, doc.rows[0].freqHz)
        assertEquals(25000, doc.rows[0].bandwidthHz)
        assertEquals(DemodMode.NFM, doc.rows[0].mode)
        assertEquals(12500, doc.rows[1].bandwidthHz)
        assertEquals(446006250L, doc.rows[1].freqHz)
        assertEquals(DemodMode.AM, doc.rows[2].mode)
        assertEquals("Repeater", doc.rows[0].notes)
    }

    @Test
    fun malformedCsvAndHeadersRejectWholeFile() {
        listOf(
                "Name,Frequency\nX,437\n",
                header + "\"unfinished",
                header + "a\"b,437625000,NFM,12500,,",
                header + "\"abc\"x,437625000,NFM,12500,,",
                "Name,Name\nA,B\n",
            )
            .forEach { assertFails { ChannelCsv.decode(it.toByteArray()) } }
        assertFails { ChannelCsv.decode(byteArrayOf(0xff.toByte())) }
        assertFails { ChannelCsv.decode("\u0000".toByteArray()) }
    }

    @Test
    fun invalidRowsAreReportedWhileValidRowsStayInPreview() {
        val doc =
            parse(
                "Bad,1,NFM,12500,,\nUnsupported,437625000,NFM,15000,,\nValid,437625000,NFM,12500,Satellites,Note\n"
            )
        assertEquals(3, doc.total)
        assertEquals(listOf(2, 3), doc.issues.map { it.record })
        assertEquals("Valid", doc.rows.single().name)
        assertTrue(doc.issues[1].reason.contains("15000"))
    }

    @Test
    fun repeatedRowsAndInvalidZonesAreExplicit() {
        val doc =
            parse(
                "One,437625000,NFM,12500,Satellites;satellites,\nONE,437625000,NFM,12500,,\nBad,437700000,NFM,12500,All,\n"
            )
        assertEquals(1, doc.rows.size)
        assertEquals(listOf("Satellites"), doc.rows.single().zones)
        assertEquals(2, doc.issues.size)
    }

    @Test
    fun fieldRowAndByteBudgetsRejectOversizeInput() {
        assertFails { ChannelCsv.decode(ByteArray(ChannelCsv.MAX_BYTES + 1)) }
        assertFails { parse("x".repeat(10001)) }
        assertFails { parse("A,437625000,NFM,12500,,\n".repeat(ChannelCsv.MAX_ROWS + 1)) }
        assertFails {
            ChannelCsv.encode(List(ChannelCsv.MAX_ROWS + 1) { channel }, ChannelCatalog())
        }
    }

    @Test
    fun skipUpdateAndKeepBothPlanWithoutMutatingAnything() {
        val existing = channel.copy(name = "One")
        val catalog = ChannelCatalog(listOf(existing))
        val doc = parse("ONE,437625000,NFM,25000,,Changed\nTwo,97400000,WFM,200000,,\n")
        val skip = ChannelCsv.plan(doc, catalog, ChannelCsv.Policy.SKIP)
        assertEquals(1, skip.duplicates)
        assertEquals(1, skip.skipped)
        assertEquals(1, skip.added)
        val update = ChannelCsv.plan(doc, catalog, ChannelCsv.Policy.UPDATE)
        assertEquals("a", update.operations.first().existingId)
        assertEquals(1, update.updated)
        val both = ChannelCsv.plan(doc, catalog, ChannelCsv.Policy.KEEP_BOTH)
        assertEquals(2, both.added)
        assertEquals(0, both.updated)
        assertEquals(channel.bandwidthHz, catalog.channels.single().bandwidthHz)
    }

    @Test
    fun multipleExistingMatchesDoNotChooseAnArbitraryUpdate() {
        val existing = channel.copy(name = "One")
        val doc = parse("One,437625000,NFM,12500,,\n")
        val plan =
            ChannelCsv.plan(
                doc,
                ChannelCatalog(listOf(existing, existing.copy(id = "b"))),
                ChannelCsv.Policy.UPDATE,
            )
        assertEquals(1, plan.ambiguous)
        assertTrue(plan.operations.isEmpty())
        assertEquals(1, plan.skipped)
    }
}
