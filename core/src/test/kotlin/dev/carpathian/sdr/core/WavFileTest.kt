package dev.carpathian.sdr.core

import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import kotlin.test.*
import org.junit.Test

internal fun wavFixture(
    rate: Int = 64000,
    channels: Int = 1,
    samples: ShortArray = ShortArray(1000) { it.toShort() },
    extras: Boolean = false,
): ByteArray {
    fun le16(out: ByteArrayOutputStream, v: Int) {
        out.write(v)
        out.write(v ushr 8)
    }
    fun le32(out: ByteArrayOutputStream, v: Int) {
        repeat(4) { out.write(v ushr (it * 8)) }
    }
    val body = ByteArrayOutputStream()
    body.write("WAVE".toByteArray())
    fun chunk(name: String, bytes: ByteArray) {
        body.write(name.toByteArray())
        le32(body, bytes.size)
        body.write(bytes)
        if (bytes.size % 2 != 0) body.write(0)
    }
    if (extras) chunk("JUNK", byteArrayOf(1, 2, 3))
    val fmt = ByteArrayOutputStream()
    le16(fmt, 1)
    le16(fmt, channels)
    le32(fmt, rate)
    le32(fmt, rate * channels * 2)
    le16(fmt, channels * 2)
    le16(fmt, 16)
    chunk("fmt ", fmt.toByteArray())
    val data = ByteArrayOutputStream()
    samples.forEach { le16(data, it.toInt()) }
    chunk("data", data.toByteArray())
    if (extras) chunk("LIST", byteArrayOf(7, 8, 9, 10, 11))
    val result = ByteArrayOutputStream()
    result.write("RIFF".toByteArray())
    le32(result, body.size())
    result.write(body.toByteArray())
    return result.toByteArray()
}

class WavFileTest {
    @Test
    fun metadataChunksMonoDecodingFragmentationSeekAndEof() {
        val dir = Files.createTempDirectory("zare-wav-read").toFile()
        try {
            for (rate in listOf(8000, 44100, 48000, 64000, 96000)) {
                val samples = ShortArray(rate / 2) { i -> (i * 37).toShort() }
                val file = File(dir, "$rate.wav")
                file.writeBytes(wavFixture(rate, 1, samples, true))
                val info = WavFile.inspect(file)
                assertEquals(rate, info.sampleRate)
                assertEquals(500L, info.durationMs)
                assertEquals(samples.size.toLong(), info.frames)
                assertTrue(info.dataOffset > 44)
                WavPcmReader(file).use { reader ->
                    val pcm = FloatArray(137)
                    var count = 0
                    while (true) {
                        val n = reader.read(pcm)
                        if (n == 0) break
                        repeat(n) { assertEquals(samples[count + it] / 32768f, pcm[it]) }
                        count += n
                    }
                    assertEquals(samples.size, count)
                    reader.seekFrame(info.frameAtMillis(123))
                    assertEquals(rate * 123L / 1000, reader.positionFrames)
                    assertTrue(reader.read(pcm) > 0)
                    assertEquals(samples[(rate * 123L / 1000).toInt()] / 32768f, pcm[0])
                    reader.seekFrame(Long.MAX_VALUE)
                    assertEquals(0, reader.read(pcm))
                    reader.seekFrame(-1)
                    assertEquals(0L, reader.positionFrames)
                }
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun stereoDownmixUsesWholeFramesAndPreservesSignedPcm() {
        val dir = Files.createTempDirectory("zare-stereo").toFile()
        try {
            val file = File(dir, "stereo.wav")
            file.writeBytes(
                wavFixture(
                    48000,
                    2,
                    shortArrayOf(-32768, 32767, 16384, 16384, -16384, -16384, 0, 0),
                )
            )
            WavPcmReader(file).use { reader ->
                val pcm = FloatArray(8)
                assertEquals(4, reader.read(pcm))
                assertEquals(-1f / 65536, pcm[0])
                assertEquals(.5f, pcm[1])
                assertEquals(-.5f, pcm[2])
                assertEquals(0f, pcm[3])
                reader.seekFrame(1)
                assertEquals(3, reader.read(pcm))
                assertEquals(.5f, pcm[0])
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun malformedCompressedTruncatedOversizedAndMisalignedAreRejected() {
        val dir = Files.createTempDirectory("zare-bad-wav").toFile()
        try {
            val file = File(dir, "bad.wav")
            val good = wavFixture()
            val broken =
                mutableListOf(
                    good.copyOf(43),
                    good.copyOf(good.size - 1),
                    good + byteArrayOf(0),
                    good.copyOf().also { it[0] = 0 },
                    good.copyOf().also { it[20] = 3 },
                    good.copyOf().also { it[22] = 3 },
                    good.copyOf().also { it[32] = 4 },
                    good.copyOf().also { it[34] = 24 },
                    good.copyOf().also { it[40] = 127 },
                )
            broken += wavFixture(48000, 2, ShortArray(3))
            broken.forEach {
                file.writeBytes(it)
                assertFails { WavFile.inspect(file) }
            }
            java.io.RandomAccessFile(file, "rw").use { it.setLength(WavFile.MAX_BYTES + 1) }
            assertFailsWith<IllegalArgumentException> { WavFile.inspect(file) }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun importPreservesBytesAndDiscardsInvalidOversizeCancelledOrExistingDestination() {
        val dir = Files.createTempDirectory("zare-import").toFile()
        try {
            val old = File(dir, "older.wav")
            val fixture = wavFixture(extras = true)
            old.writeBytes(fixture)
            val dest = File(dir, "new.wav")
            val info = WavImport.copy(fixture.inputStream(), dest)
            assertContentEquals(fixture, dest.readBytes())
            assertEquals(64000, info.sampleRate)
            assertFails { WavImport.copy(fixture.inputStream(), old) }
            assertContentEquals(fixture, old.readBytes())
            val bad = File(dir, "bad.wav")
            assertFails { WavImport.copy(byteArrayOf(1, 2, 3).inputStream(), bad) }
            assertFails { WavImport.copy(fixture.inputStream(), bad, 44) }
            assertFails { WavImport.copy(fixture.inputStream(), bad) { error("Cancelled") } }
            assertFalse(bad.exists())
            assertFalse(File(dir, "bad.wav.partial").exists())
            assertContentEquals(fixture, old.readBytes())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun durationAndChunkBudgetsRejectSparseOrExcessiveContainersWithoutReadingPayload() {
        val dir = Files.createTempDirectory("zare-wav-limits").toFile()
        try {
            val file = File(dir, "long.wav")
            file.writeBytes(wavFixture(8000, 1, ShortArray(1)))
            java.io.RandomAccessFile(file, "rw").use { out ->
                val data = (8000 * 1800 + 1) * 2
                out.setLength(44 + data.toLong())
                fun put(at: Long, value: Int) {
                    out.seek(at)
                    repeat(4) { out.write(value ushr (8 * it)) }
                }
                put(4, 36 + data)
                put(40, data)
            }
            assertFailsWith<IllegalArgumentException> { WavFile.inspect(file) }
            val many =
                wavFixture() +
                    ByteArray(8 * 4097) { i -> if (i % 8 < 4) "JUNK"[i % 8].code.toByte() else 0 }
            val size = many.size - 8
            repeat(4) { many[4 + it] = (size ushr (8 * it)).toByte() }
            file.writeBytes(many)
            assertFailsWith<IllegalArgumentException> { WavFile.inspect(file) }
            val huge = wavFixture().also { repeat(4) { n -> it[16 + n] = 0xff.toByte() } }
            file.writeBytes(huge)
            assertFailsWith<IllegalArgumentException> { WavFile.inspect(file) }
        } finally {
            dir.deleteRecursively()
        }
    }
}
