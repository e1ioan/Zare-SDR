package dev.carpathian.sdr.core

import java.io.*
import java.nio.file.Files
import java.time.*
import kotlin.test.*
import org.junit.Test

class LibraryAssetTest {
    private val date = Instant.parse("2026-10-31T11:00:00Z").toEpochMilli()
    private val a =
        LibraryItem(
            "a",
            AssetKind.AUDIO,
            "Știri Porto",
            "audio/file.wav",
            date,
            1.0,
            97400000,
            64000,
            "WFM",
            128044,
            "Weather bulletin",
            channelId = "c",
            channelName = "Radio Comercial",
        )

    @Test
    fun hfAndHighTunerFrequenciesSurviveWavMetadataAndLegacyRecovery() {
        val dir = Files.createTempDirectory("library-frequency-limits").toFile()
        try {
            for (hz in listOf(500_000L, 1_000_000L, 7_000_000L, 2_200_000_000L)) {
                val file = File(dir, "Zare-20261031-110000-000-${hz}Hz-AM-USB-fixture.wav")
                PcmWavWriter(file).use {
                    it.write(FloatArray(64), 64)
                    it.finish()
                }
                assertEquals(hz, LibraryFiles.inspect(file).freqHz)
                assertEquals(
                    hz,
                    LegacyChannelMigration.read(null, setOf(hz.toString()))
                        .stations
                        .single()
                        .radio
                        .frequencyHz,
                )
                Capabilities("Neutral", sampleRates = setOf(1024000)).validate(RadioConfig(hz))
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun iqLibraryFrequencyUsesTheRecordedChannelOffset() {
        val dir = Files.createTempDirectory("library-iq-offset").toFile()
        try {
            val center = 438_475_000L
            val offset = 25_000
            val receiver = ReceiverSettings(DemodMode.NFM)
            val legacy = File(dir, "offset.asdriq")
            DataOutputStream(legacy.outputStream()).use {
                ReferenceIq.writeHeader(
                    it,
                    IqMetadata(RadioConfig(center, 1_024_000), date, 1, false, receiver, offset),
                )
                it.write(byteArrayOf(1, 2))
            }
            assertEquals(center + offset, LibraryFiles.inspect(legacy).freqHz)
            val portable = File(dir, "offset.sigmf")
            portable.outputStream().use { output ->
                SigMfArchive.write(
                    output,
                    1,
                    SampleFormat.CS16_LE,
                    2_000_000,
                    "Fixture",
                    "Test",
                    receiver,
                    offset,
                ) { writer ->
                    writer.write(
                        BorrowedIqBlock(byteArrayOf(1, 2, 3, 4), 4, SampleFormat.CS16_LE, 17),
                        center,
                    )
                }
            }
            assertEquals(center + offset, LibraryFiles.inspect(portable).freqHz)
            assertEquals(center, SigMfArchive.inspect(portable).recording.segments.first().centerHz)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun searchMatchesUnicodeNotesFrequencyDateAndRelatedChannel() {
        for (q in
            listOf(
                "stiri",
                "bulletin",
                "97.4",
                "97,400",
                "97400000",
                "2026-10-31",
                "comercial",
                "porto 97",
            )) assertEquals(listOf(a), LibraryFilter().apply(listOf(a), q, ZoneOffset.UTC), q)
        assertTrue(LibraryFilter().apply(listOf(a), "438").isEmpty())
    }

    @Test
    fun filtersSeparateTrashTypesDatesAndUnknownFrequencies() {
        val iq = a.copy(id = "iq", kind = AssetKind.IQ, freqHz = 437625000)
        val unknown = a.copy(id = "unknown", freqHz = 0)
        val trash = a.copy(id = "trash", deletedAt = date)
        val list = listOf(a, iq, unknown, trash)
        assertEquals(3, LibraryFilter().apply(list, "").size)
        assertEquals(listOf(trash), LibraryFilter(trash = true).apply(list, ""))
        assertEquals(
            listOf(iq),
            LibraryFilter(kind = AssetKind.IQ, fromHz = 430000000, toHz = 440000000).apply(list, ""),
        )
        assertTrue(
            LibraryFilter(toDate = LocalDate.parse("2026-10-30"))
                .apply(list, "", ZoneOffset.UTC)
                .isEmpty()
        )
        assertEquals(2, LibraryFilter(toHz = 440000000).apply(list, "").size)
        assertEquals(
            listOf(a),
            LibraryFilter(channelId = "c", kind = AssetKind.AUDIO, fromHz = 97000000)
                .apply(list, "")
                .filter { it.id == "a" },
        )
    }

    @Test
    fun datesRespectPhoneTimezoneAndSortingIsStable() {
        val item = a.copy(startedAt = Instant.parse("2026-10-31T00:30:00Z").toEpochMilli())
        val filter = LibraryFilter(fromDate = LocalDate.parse("2026-10-31"))
        assertEquals(1, filter.apply(listOf(item), "", ZoneOffset.UTC).size)
        assertEquals(0, filter.apply(listOf(item), "", ZoneOffset.ofHours(-7)).size)
        val old = a.copy(id = "b", startedAt = date - 1000)
        assertEquals(listOf(a, old), LibraryFilter().apply(listOf(old, a), ""))
        assertEquals(
            listOf(old, a),
            LibraryFilter(sort = LibrarySort.OLDEST).apply(listOf(a, old), ""),
        )
        assertFails { LibraryFilter(fromHz = 200, toHz = 100) }
    }

    @Test
    fun managedPathsRejectTraversalAndLinks() {
        val dir = Files.createTempDirectory("library-paths").toFile()
        try {
            File(dir, "audio").mkdirs()
            assertEquals(File(dir, "audio/a.wav"), LibraryFiles.resolve(dir, "audio/a.wav"))
            for (path in
                listOf(
                    "../a.wav",
                    "/tmp/a.wav",
                    "audio/../a.wav",
                    "database/a.wav",
                    "audio/a.partial",
                    "iq/a.wav",
                )) assertFails { LibraryFiles.resolve(dir, path) }
            val outside = Files.createTempDirectory("outside-library").toFile()
            try {
                Files.createSymbolicLink(
                    File(dir, "audio/link.wav").toPath(),
                    File(outside, "a.wav").toPath(),
                )
                assertFails { LibraryFiles.resolve(dir, "audio/link.wav") }
            } finally {
                outside.deleteRecursively()
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun nativeWavMetadataComesFromFileClockAndReadableFilename() {
        val dir = Files.createTempDirectory("library-wav").toFile()
        try {
            val file = File(dir, "Zare-20261031-094200-000-437625000Hz-NFM-USB-UMKA.wav")
            PcmWavWriter(file).use {
                it.write(FloatArray(640), 640)
                it.finish()
            }
            val m = LibraryFiles.inspect(file)
            assertEquals(437625000L, m.freqHz)
            assertEquals("NFM", m.mode)
            assertEquals("USB", m.source)
            assertEquals(64000, m.sampleRate)
            assertEquals(.01, m.durationS, .000001)
            assertEquals(Instant.parse("2026-10-31T09:42:00Z").toEpochMilli(), m.startedAt)
            val imported = File(dir, "Imported-Other.wav")
            file.copyTo(imported)
            val other = LibraryFiles.inspect(imported)
            assertEquals(0L, other.freqHz)
            assertEquals("", other.mode)
            assertEquals("IMPORT", other.source)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun iqHeaderWinsAndNamesAreUniqueSanitizedAndPartialFilesReject() {
        val dir = Files.createTempDirectory("library-iq").toFile()
        try {
            val one = LibraryFiles.iqName(437625000, DemodMode.NFM, false, "UMKA/../1", date)
            assertFalse(one.contains('/'))
            assertNotEquals(
                one,
                LibraryFiles.iqName(437625000, DemodMode.NFM, false, "UMKA/../1", date),
            )
            val file = File(dir, one)
            val metadata = IqMetadata(RadioConfig(437625000), date, 100, true)
            DataOutputStream(file.outputStream()).use {
                ReferenceIq.writeHeader(it, metadata)
                it.write(ByteArray(200))
            }
            val parsed = LibraryFiles.inspect(file)
            assertEquals(437625000L, parsed.freqHz)
            assertEquals("TEST", parsed.source)
            assertEquals(100.0 / 1024000, parsed.durationS)
            val partial = File(dir, "incomplete.asdriq")
            partial.writeBytes(byteArrayOf(1, 2))
            assertFails { LibraryFiles.inspect(partial) }
        } finally {
            dir.deleteRecursively()
        }
    }
}
