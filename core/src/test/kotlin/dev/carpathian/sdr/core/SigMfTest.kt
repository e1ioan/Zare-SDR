package dev.carpathian.sdr.core

import dev.carpathian.sdr.core.textpaint.PaintHint
import dev.carpathian.sdr.core.textpaint.PaintTarget
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith

class SigMfTest {
    @Test
    fun originalBytesAndIndicesRoundTripAcrossRetuneAndGapsAtNativeRates() {
        val time = Instant.parse("2026-11-10T20:00:00.125Z")
        val cases = listOf(
            SampleFormat.CU8 to 2_048_000,
            SampleFormat.CS16_LE to 2_000_000,
            SampleFormat.CS16_LE to 5_120_000,
            SampleFormat.CF32_LE to 2_000_000,
        )
        for ((format, rate) in cases) {
            val data = ByteArrayOutputStream()
            val writer = SigMf.Writer(data, format, rate, "Test source", "Zare")
            val width = format.bytesPerComplex
            fun block(seed: Int, index: Long, reason: String? = null) =
                BorrowedIqBlock(ByteArray(3 * width) { (seed + it).toByte() }, 2 * width, format, index, reason)
            val a = block(0, 512)
            val b = block(10, 514)
            val c = block(20, 516)
            val d = block(30, 700, "USB \"gap\"")
            val e = block(40, 702, "Unknown duration")
            writer.write(a, 438_375_000, time)
            writer.write(b, 438_375_000)
            writer.write(c, 438_475_000)
            writer.write(d, 438_475_000)
            writer.write(e, 438_475_000)

            for (outside in listOf(0L, 511L, 518L, 699L, 704L)) {
                assertEquals(false, writer.markM17EncryptedSample(outside))
            }
            assertEquals(false, writer.recording().m17EncryptedStreamObserved)
            assertEquals(true, writer.markM17EncryptedSample(702L))
            val expected = writer.recording()
            val metadata = ByteArrayOutputStream()
            SigMf.writeMetadata(metadata, expected)
            assertEquals(
                listOf(0L, 4L, 6L, 8L),
                expected.segments.map { it.sampleStart },
            )
            assertEquals(listOf(512L, 516L, 700L, 702L), expected.segments.map { it.globalIndex })
            assertEquals(time, expected.segments.first().time)
            val decoded = SigMf.readMetadata(metadata.toByteArray().inputStream(), data.size().toLong())
            assertEquals(expected, decoded)

            val replayed = ByteArrayOutputStream()
            val positions = mutableListOf<Triple<Long, Long, String?>>()
            SigMf.readBlocks(data.toByteArray().inputStream(), decoded) { center, block ->
                assertEquals(format, block.format)
                replayed.write(block.bytes, 0, block.byteCount)
                positions.add(Triple(center, block.firstComplexSample, block.discontinuity))
            }
            assertEquals(
                listOf(
                    Triple(438_375_000L, 512L, null),
                    Triple(438_475_000L, 516L, "Hardware retune"),
                    Triple(438_475_000L, 700L, "USB \"gap\""),
                    Triple(438_475_000L, 702L, "Unknown duration"),
                ),
                positions,
            )
            assertContentEquals(
                listOf(a, b, c, d, e).flatMap { it.bytes.take(it.byteCount) }.toByteArray(),
                replayed.toByteArray(),
            )
        }
    }

    @Test
    fun encryptionObservationAndSpectrogramHintRoundTripIndependently() {
        val bytes = ByteArray(40)
        val writer = SigMf.Writer(ByteArrayOutputStream(), SampleFormat.CU8, 1_024_000, null, null)
        writer.write(BorrowedIqBlock(bytes, bytes.size, SampleFormat.CU8, 0L), 145_500_000)
        val original = writer.recording()
        for (observed in listOf(false, true)) {
            for (hint in listOf(null, PaintHint(PaintTarget.RF, 1, 8, 18_000))) {
                val recording = original.copy(m17EncryptedStreamObserved = observed, paintHint = hint)
                val metadata = ByteArrayOutputStream()
                SigMf.writeMetadata(metadata, recording)
                assertEquals(recording, SigMf.readMetadata(metadata.toByteArray().inputStream(), bytes.size.toLong()))
            }
        }
    }

    @Test
    fun externalPairDefaultsSourceIndexAndRejectsUnsupportedOrInvalidMetadata() {
        val json = """
            {
              "global":{"core:version":"1.2.5","core:datatype":"ci16_le","core:sample_rate":2000000},
              "captures":[{"core:sample_start":0,"core:frequency":438475000}],
              "annotations":[]
            }
        """.trimIndent()
        fun read(text: String = json, bytes: Long = 8) = SigMf.readMetadata(text.byteInputStream(), bytes)
        assertEquals(0L, read().segments.single().globalIndex)
        assertEquals(2L, read().samples)
        assertFails { read(bytes = 7) }
        assertFails { read(json.replace("ci16_le", "ri16_le")) }
        assertFails { read(json.replace("2000000", "2000000.5")) }
        assertFails { read(json.replace("2000000", "2000000,\"core:num_channels\":2")) }
        assertFails { read(json.replace("438475000", "438475000,\"core:header_bytes\":4")) }
        assertFails { read(json.replace("438475000", "438475000,\"core:global_index\":9223372036854775807")) }
        assertFails { read(json + "{}") }
        assertFails { read(" ".repeat(1_048_577) + json) }
        assertFailsWith<EOFException> {
            SigMf.readBlocks(ByteArray(4).inputStream(), read()) { _, _ -> true }
        }
        assertFails {
            SigMf.readBlocks(ByteArray(9).inputStream(), read()) { _, _ -> true }
        }
    }

    @Test
    fun writerRejectsTypeChangesAndOverlappingClockBeforeWritingAndReplayCanStop() {
        val data = ByteArrayOutputStream()
        val writer = SigMf.Writer(data, SampleFormat.CS16_LE, 2_000_000)
        val block = BorrowedIqBlock(ByteArray(16_640), 16_640, SampleFormat.CS16_LE, 200)
        writer.write(block, 438_475_000)
        assertFails { writer.write(block, 438_475_000) }
        assertFails { writer.write(block.copy(format = SampleFormat.CU8), 438_475_000) }
        assertEquals(16_640, data.size())
        var blocks = 0
        SigMf.readBlocks(data.toByteArray().inputStream(), writer.recording()) { _, replay ->
            assertEquals(4096, replay.complexCount)
            blocks++
            false
        }
        assertEquals(1, blocks)
    }
}
