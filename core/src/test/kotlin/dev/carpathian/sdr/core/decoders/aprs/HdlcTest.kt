package dev.carpathian.sdr.core.decoders.aprs

import dev.carpathian.sdr.core.decoders.ax25.*
import java.io.File
import kotlin.test.*

class HdlcTest {
    private fun wire(): ByteArray =
        File("src/test/resources/decoders/aprs/expected-wire.hex")
            .readLines()
            .first()
            .chunked(2)
            .map { it.toInt(16).toByte() }
            .toByteArray()

    private val flag = listOf(false, true, true, true, true, true, true, false)

    private fun stuffed(bytes: ByteArray): List<Boolean> = buildList {
        var ones = 0
        for (b in bytes) repeat(8) { i ->
            val bit = b.toInt() and (1 shl i) != 0
            add(bit)
            ones = if (bit) ones + 1 else 0
            if (ones == 5) {
                add(false)
                ones = 0
            }
        }
    }

    private fun framing(wire: ByteArray) = flag + stuffed(wire) + flag

    @Test
    fun stuffedConcatenatedRepeatedCorruptAndTruncatedFrames() {
        val raw = wire()
        val outputs = ArrayList<Ax25Frame>()
        val h = HdlcFramer(outputs::add)
        val frame = framing(raw)
        (frame + frame + frame).forEach(h::bit)
        assertEquals(3, outputs.size)
        val bad = raw.copyOf()
        bad[20] = (bad[20].toInt() xor 1).toByte()
        framing(bad).forEach(h::bit)
        assertEquals(3, outputs.size)
        assertTrue(h.rejected > 0)
        frame.take(frame.size / 2).forEach(h::bit)
        h.reset()
        frame.drop(frame.size / 2).forEach(h::bit)
        assertEquals(3, outputs.size)
        frame.forEach(h::bit)
        assertEquals(4, outputs.size)
    }

    @Test
    fun abortOversizeAndInvalidStuffingAreBoundedAndRecover() {
        val outputs = ArrayList<Ax25Frame>()
        val h = HdlcFramer(outputs::add)
        flag.forEach(h::bit)
        repeat(100_000) { h.bit(false) }
        flag.forEach(h::bit)
        flag.forEach(h::bit)
        repeat(10) { h.bit(true) }
        flag.forEach(h::bit)
        (flag + listOf(false, true, true, true, true, true, true, false, false) + flag).forEach(
            h::bit
        )
        assertTrue(outputs.isEmpty())
        assertTrue(h.rejected > 0)
        framing(wire()).forEach(h::bit)
        assertEquals(1, outputs.size)
    }

    private fun withCrc(bytes: ByteArray): ByteArray {
        val crc = Ax25Frame.crc(bytes) xor 0xffff
        return bytes + byteArrayOf(crc.toByte(), (crc ushr 8).toByte())
    }

    @Test
    fun validGenericAx25AndBinaryInformationRemainAccessible() {
        val ui = wire()
        val addr = ui.copyOfRange(0, 28)
        val binary = byteArrayOf(0, 0x80.toByte(), 0xff.toByte())
        val frame =
            assertNotNull(Ax25Frame.parse(withCrc(addr + byteArrayOf(3, 0xf0.toByte()) + binary)))
        assertContentEquals(binary, frame.copyInformation())
        assertIs<AprsReport.Unsupported>(AprsParser.parse(frame))
        val nonUi = assertNotNull(Ax25Frame.parse(withCrc(addr + byteArrayOf(0x2f) + binary)))
        assertFalse(nonUi.isUi)
        assertNull(nonUi.pid)
        assertNull(AprsParser.parse(nonUi))
        assertContentEquals(binary, nonUi.copyInformation())
        val pollUi =
            assertNotNull(
                Ax25Frame.parse(
                    withCrc(addr + byteArrayOf(0x13, 0xf0.toByte()) + ">test".toByteArray())
                )
            )
        assertIs<AprsReport.Status>(AprsParser.parse(pollUi))
    }
}
