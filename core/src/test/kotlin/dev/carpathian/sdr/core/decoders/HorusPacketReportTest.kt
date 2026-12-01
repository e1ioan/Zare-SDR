package dev.carpathian.sdr.core.decoders

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.*
import org.junit.Test

class HorusPacketReportTest {
    private val clock = IqClock("fixture", "segment", 2048000, 434000000)

    private fun packet(v2: Boolean, lat: Float = -34f, sats: Int = 9): ByteArray {
        val data = ByteArray(if (v2) 32 else 22)
        val b = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        if (v2) b.putShort(513) else b.put(7)
        b.putShort(6553)
            .put(12)
            .put(34)
            .put(56)
            .putFloat(lat)
            .putFloat(138f)
            .putShort(1234)
            .put(15)
            .put(sats.toByte())
            .put(-12)
            .put(170.toByte())
        var crc = 0xffff
        for (i in 0 until data.size - 2) {
            crc = crc xor ((data[i].toInt() and 255) shl 8)
            repeat(8) { crc = ((crc shl 1) xor if (crc and 32768 != 0) 0x1021 else 0) and 65535 }
        }
        data[data.size - 2] = crc.toByte()
        data[data.size - 1] = (crc shr 8).toByte()
        return data
    }

    @Test
    fun standardFieldsAndCrcGateBothVersions() {
        for (v2 in listOf(false, true)) {
            val bytes = packet(v2)
            val r = HorusPacketReport.parse(clock, 100, 2000, bytes)!!
            assertEquals(if (v2) 513 else 7, r.payloadId)
            assertEquals("12:34:56", r.payloadTime)
            assertEquals(1234, r.altitudeMetres)
            assertEquals(-12, r.temperatureC)
            assertEquals(3.333333, r.batteryVolts, 0.00001)
            assertEquals(-34.0, r.latitude!!, 0.0)
            bytes[8] = (bytes[8].toInt() xor 1).toByte()
            assertNull(HorusPacketReport.parse(clock, 100, 2000, bytes))
            assertNull(HorusPacketReport.parse(clock, 100, 2000, ByteArray(16)))
        }
    }

    @Test
    fun invalidFixNeverCreatesPositionAndTargetsStayBounded() {
        assertNull(HorusPacketReport.parse(clock, 100, 2000, packet(false, Float.NaN))!!.latitude)
        assertNull(HorusPacketReport.parse(clock, 100, 2000, packet(true, sats = 0))!!.latitude)
        val table = ReceivedTargetReducer()
        repeat(100) {
            table.accept(HorusPacketReport.parse(clock, it.toLong(), 2000, packet(true))!!)
        }
        val t = table.snapshot().single()
        assertEquals("horus:fixture:513", t.id)
        assertEquals(64, t.trail.size)
        table.clear("horus")
        assertTrue(table.snapshot().isEmpty())
    }
}
