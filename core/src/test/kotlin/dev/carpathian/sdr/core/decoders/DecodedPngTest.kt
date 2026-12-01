package dev.carpathian.sdr.core.decoders

import java.util.zip.CRC32
import kotlin.test.*

class DecodedPngTest {
    private fun png() =
        javaClass.getResourceAsStream("/decoders/pd120-expected.png")!!.use { it.readBytes() }

    @Test
    fun validatesRealReferencePngAndRejectsTruncationAndCorruption() {
        val bytes = png()
        assertEquals(DecodedPngInfo(640, 496), DecodedPng.inspect(bytes))
        for (length in listOf(0, 7, 32, bytes.size - 1, bytes.size - 12)) assertFailsWith<
            IllegalArgumentException
        > {
            DecodedPng.inspect(bytes.copyOf(length))
        }
        val corrupt = bytes.copyOf()
        corrupt[50] = (corrupt[50].toInt() xor 1).toByte()
        assertFailsWith<IllegalArgumentException> { DecodedPng.inspect(corrupt) }
        assertFailsWith<IllegalArgumentException> { DecodedPng.inspect(bytes + byteArrayOf(0)) }
    }

    @Test
    fun rejectsExcessiveDimensionsBeforeAnyPixelAllocation() {
        val bytes = png()
        // Valid IHDR checksum but a huge width: validate geometry before decoding.
        bytes[16] = 0x7f
        bytes[17] = 0xff.toByte()
        bytes[18] = 0xff.toByte()
        bytes[19] = 0xff.toByte()
        val crc = CRC32().also { it.update(bytes, 12, 17) }.value
        repeat(4) { bytes[29 + it] = (crc ushr (24 - it * 8)).toByte() }
        val error = assertFailsWith<IllegalArgumentException> { DecodedPng.inspect(bytes) }
        assertTrue(error.message!!.contains("dimensions"))
        assertFailsWith<IllegalArgumentException> {
            DecodedPng.inspect(ByteArray(DecodedPng.MAX_BYTES + 1))
        }
    }

    @Test
    fun fullHeightScopeCanBeSavedAndReopenedWithinBoundedPngBudget() {
        val image =
            java.awt.image.BufferedImage(640, 2048, java.awt.image.BufferedImage.TYPE_INT_RGB)
        val random = java.util.Random(92)
        val pixels = IntArray(640 * 2048) { random.nextInt() }
        image.setRGB(0, 0, 640, 2048, pixels, 0, 640)
        val output = java.io.ByteArrayOutputStream()
        javax.imageio.ImageIO.write(image, "png", output)
        val bytes = output.toByteArray()
        assertTrue(bytes.size > 2_000_000)
        assertEquals(DecodedPngInfo(640, 2048), DecodedPng.inspect(bytes))
        val reopened = javax.imageio.ImageIO.read(java.io.ByteArrayInputStream(bytes))
        assertEquals(pixels.last() and 0xffffff, reopened.getRGB(639, 2047) and 0xffffff)
    }
}
