package dev.carpathian.sdr

import dev.carpathian.sdr.core.decoders.voice.VoiceKeySpec
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class DmrKeyInputTest {
    @Test
    fun basicKeyFormsAndPinnedNumberTable() {
        val profile = VoiceKeySpec.MOTOROLA_BP
        fun read(value: String) = decodeDmrEditorKey(value, profile)
        val hash = java.security.MessageDigest.getInstance("SHA-256")
        for (number in 1..255) hash.update(read(number.toString()))
        org.junit.Assert.assertEquals(
            "89d0ea0273558712751083d7dee3ce91eabb726404049c39bea40a7016fbe719",
            hash.digest().joinToString("") { "%02x".format(it) },
        )
        for (value in listOf("0x1F00", "1f00", "0X1f00")) org.junit.Assert.assertArrayEquals(
            read("1"),
            read(value),
        )
        org.junit.Assert.assertArrayEquals(byteArrayOf(0x01, 0x23), read("0123"))
        org.junit.Assert.assertArrayEquals(byteArrayOf(0, 0), read("0x0000"))
        for (s in listOf("", "0", "256", "-1", "1g00", "0xab", "0x12345", "12345")) {
            org.junit.Assert.assertThrows(IllegalArgumentException::class.java) { read(s) }
        }
    }

    @Test
    fun bpPreviewDescribesExactlyHowTheEnteredValueWillBeSaved() {
        val cases =
            mapOf(
                "1" to "Key number 1 → word 0x1F00",
                "042" to "Key number 42 → word 0xE22D",
                "255" to "Key number 255 → word 0x98F6",
                "0255" to "Hex word 0x0255 (not a numbered key)",
                "1f00" to "Hex word 0x1F00 (not a numbered key)",
                "0X1f00" to "Hex word 0x1F00 (not a numbered key)",
                "0000" to "Hex word 0x0000 (not a numbered key)",
            )
        for ((input, expected) in cases) {
            val key = requireNotNull(parseMotorolaBasicKey(input))
            org.junit.Assert.assertEquals(expected, key.interpretation())
            assertArrayEquals(decodeDmrEditorKey(input, VoiceKeySpec.MOTOROLA_BP), key.toKeyBytes())
        }
        for (input in listOf("", "0", "256", "0x", "0x12", "GG00")) {
            org.junit.Assert.assertNull(parseMotorolaBasicKey(input))
        }
    }

    @Test
    fun oddLengthInputIsLeftPaddedForEachAlgorithm() {
        for ((algorithm, bytes) in
            listOf(
                VoiceKeySpec.AES_256 to 32,
                VoiceKeySpec.AES_128 to 16,
                VoiceKeySpec.ARC4 to 5,
            )) {
            val expected = ByteArray(bytes)
            expected[bytes - 2] = 0x01
            expected[bytes - 1] = 0x23
            assertArrayEquals(expected, decodeDmrEditorKey("123", algorithm))
        }
    }

    @Test
    fun fullLengthKeyPreservesOrderAndLeadingZeros() {
        assertArrayEquals(
            byteArrayOf(0x00, 0xAB.toByte(), 0x10, 0x23, 0x00),
            decodeDmrEditorKey("00aB102300", VoiceKeySpec.ARC4),
        )
    }

    @Test
    fun blankOversizedAndNonHexInputAreRejected() {
        for (hex in listOf("", "123456789ab", "12g")) {
            assertThrows(IllegalArgumentException::class.java) {
                decodeDmrEditorKey(hex, VoiceKeySpec.ARC4)
            }
        }
    }
}
