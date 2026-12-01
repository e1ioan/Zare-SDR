package dev.carpathian.sdr

import java.io.ByteArrayInputStream
import org.junit.Assert.*
import org.junit.Test

class SsdvPacketReaderTest {
    @Test
    fun fragmentedInputKeepsPacketBoundariesAndReportsTrailingBytes() {
        for (size in listOf(64, 128, 256)) {
            val bytes = ByteArray(size * 3 + 17) { it.toByte() }
            val stream =
                object : ByteArrayInputStream(bytes) {
                    override fun read(b: ByteArray, off: Int, len: Int) =
                        super.read(b, off, minOf(3, len))
                }
            val packet = ByteArray(size)
            repeat(3) { index ->
                assertEquals(size, readSsdvPacket(stream, packet))
                assertArrayEquals(bytes.copyOfRange(index * size, (index + 1) * size), packet)
            }
            assertEquals(17, readSsdvPacket(stream, packet))
            assertEquals(0, readSsdvPacket(stream, packet))
        }
    }
}
