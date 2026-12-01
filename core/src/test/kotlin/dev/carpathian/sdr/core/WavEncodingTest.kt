package dev.carpathian.sdr.core

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import kotlin.test.*
import org.junit.Test

class WavEncodingTest {
    private fun wav(
        format: Int,
        bits: Int,
        channels: Int,
        data: ByteArray,
        extensible: Boolean = false,
        valid: Int = bits,
    ): ByteArray {
        val fmtSize = if (extensible) 40 else 16
        return ByteBuffer.allocate(12 + 8 + fmtSize + 8 + data.size + (data.size and 1))
            .order(ByteOrder.LITTLE_ENDIAN)
            .apply {
                put("RIFF".toByteArray())
                putInt(capacity() - 8)
                put("WAVEfmt ".toByteArray())
                putInt(fmtSize)
                putShort((if (extensible) 0xfffe else format).toShort())
                putShort(channels.toShort())
                putInt(44100)
                putInt(44100 * channels * bits / 8)
                putShort((channels * bits / 8).toShort())
                putShort(bits.toShort())
                if (extensible) {
                    putShort(22)
                    putShort(valid.toShort())
                    putInt(if (channels == 2) 3 else 4)
                    putInt(format)
                    put(
                        byteArrayOf(
                            0,
                            0,
                            16,
                            0,
                            128.toByte(),
                            0,
                            0,
                            170.toByte(),
                            0,
                            56,
                            155.toByte(),
                            113,
                        )
                    )
                }
                put("data".toByteArray())
                putInt(data.size)
                put(data)
            }
            .array()
    }

    private fun payload(bits: Int, float: Boolean, values: List<Double>): ByteArray =
        ByteBuffer.allocate(values.size * bits / 8)
            .order(ByteOrder.LITTLE_ENDIAN)
            .apply {
                values.forEach { v ->
                    if (float) {
                        if (bits == 32) putFloat(v.toFloat()) else putDouble(v)
                    } else {
                        val n = (v * (1L shl (bits - 1))).toLong()
                        if (bits == 8) put((n + 128).toByte())
                        else repeat(bits / 8) { put((n shr (8 * it)).toByte()) }
                    }
                }
            }
            .array()

    private fun withFile(bytes: ByteArray, test: (File) -> Unit) {
        val dir = Files.createTempDirectory("wav-encoding").toFile()
        try {
            val file = File(dir, "audio.wav")
            file.writeBytes(bytes)
            test(file)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun integerDepthsAndFloatDepthsReadWholeFramesSeekAndPreserveTheFileClock() {
        for ((format, bits) in listOf(1 to 8, 1 to 16, 1 to 24, 1 to 32, 3 to 32, 3 to 64)) {
            val values = listOf(-1.0, -.5, 0.0, .5)
            for (channels in 1..2) {
                val interleaved =
                    values.flatMap { v -> if (channels == 1) listOf(v) else listOf(v, 0.0) }
                withFile(wav(format, bits, channels, payload(bits, format == 3, interleaved))) { f
                    ->
                    WavPcmReader(f).use { r ->
                        assertEquals(44100, r.info.sampleRate)
                        assertEquals(4L, r.info.frames)
                        assertEquals(bits, r.info.bitsPerSample)
                        assertEquals(channels * bits / 8, r.info.blockAlign)
                        val block = FloatArray(3)
                        assertEquals(3, r.read(block))
                        repeat(3) { assertEquals((values[it] / channels).toFloat(), block[it]) }
                        assertEquals(1, r.read(block))
                        assertEquals((.5 / channels).toFloat(), block[0])
                        assertEquals(0, r.read(block))
                        r.seekFrame(1)
                        assertEquals(3, r.read(block))
                        assertEquals((-.5 / channels).toFloat(), block[0])
                    }
                }
            }
        }
    }

    @Test
    fun extensiblePcmAndFloatUseTheDeclaredSubtypeAndLeftAlignedValidBits() {
        for (format in listOf(1, 3)) {
            val b =
                wav(
                    format,
                    32,
                    2,
                    payload(32, format == 3, listOf(-.5, 0.0, .5, .5)),
                    true,
                    if (format == 1) 24 else 32,
                )
            withFile(b) { f ->
                WavPcmReader(f).use { r ->
                    val pcm = FloatArray(2)
                    assertEquals(2, r.read(pcm))
                    assertContentEquals(floatArrayOf(-.25f, .5f), pcm)
                }
            }
        }
    }

    @Test
    fun floatingPointNanInfinityAndOutOfRangeSamplesCannotPoisonDecoders() {
        for (bits in listOf(32, 64)) withFile(
            wav(
                3,
                bits,
                1,
                payload(
                    bits,
                    true,
                    listOf(
                        Double.NaN,
                        Double.POSITIVE_INFINITY,
                        Double.NEGATIVE_INFINITY,
                        -2.0,
                        2.0,
                    ),
                ),
            )
        ) { f ->
            WavPcmReader(f).use { r ->
                val pcm = FloatArray(5)
                assertEquals(5, r.read(pcm))
                assertContentEquals(floatArrayOf(0f, 0f, 0f, -1f, 1f), pcm)
            }
        }
    }

    @Test
    fun floatImportPreservesOriginalBytesAndMetadata() {
        val bytes = wav(3, 32, 2, payload(32, true, listOf(-.5, .5, .25, .75)))
        withFile(bytes) { original ->
            val dest = File(original.parentFile, "import.wav")
            val info = WavImport.copy(bytes.inputStream(), dest)
            assertContentEquals(bytes, dest.readBytes())
            assertEquals(WavEncoding.IEEE_FLOAT, info.encoding)
            assertEquals(32, info.bitsPerSample)
            assertEquals(2L, info.frames)
        }
    }

    @Test
    fun malformedExtendedFormatsAlignmentAndUnknownCompressionStayRejected() {
        val good = wav(1, 32, 1, payload(32, false, listOf(.5)), true)
        val broken =
            listOf(
                good.copyOf().also { it[36] = 21 }, // cbSize
                good.copyOf().also { it[38] = 33 }, // valid bits exceed container
                good.copyOf().also { it[44] = 17 }, // unknown subtype
                good.copyOf().also { it[48] = 1 }, // wrong GUID family
                good.copyOf().also { it[32] = 8 }, // invalid alignment
                wav(17, 16, 1, byteArrayOf(0, 0)), // ADPCM is not PCM
                wav(3, 16, 1, byteArrayOf(0, 0)), // invalid float depth
            )
        broken.forEach { bytes -> withFile(bytes) { assertFails { WavFile.inspect(it) } } }
    }
}
