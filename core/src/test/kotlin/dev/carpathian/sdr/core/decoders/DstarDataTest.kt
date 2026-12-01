package dev.carpathian.sdr.core.decoders

import kotlin.test.*

class DstarDataTest {
    private val call = "CT1TEST "
    private val gga = "\$GPGGA,123519,4807.038,N,01131.000,E,1,08,0.9,545.4,M,46.9,M,,*47\r"
    private val rmc = "\$GPRMC,123519,A,4807.038,N,01131.000,E,022.4,084.4,230394,003.1,W*6A\r"

    private fun nmea(s: String) = "\$$s*%02X\r".format(s.fold(0) { a, c -> a xor c.code })

    @Test
    fun navigation() {
        val a = assertNotNull(DstarGps.parse(gga, call))
        assertEquals(48.1173, a.latitude, 1e-6)
        assertEquals(11.5166667, a.longitude, 1e-6)
        assertEquals(545.4, a.altitudeMeters)
        assertEquals("123519", a.gpsTime)
        val b = assertNotNull(DstarGps.parse(rmc, call))
        assertEquals(22.4, b.speedKnots)
        assertEquals(84.4, b.course)
        assertEquals("230394 123519", b.gpsTime)
        for (bad in
            listOf(
                gga.replace("47", "01"),
                nmea("GPGGA,123519,4807.038,N,01131.000,E,0,08,0.9,545.4,M,46.9,M,,"),
                nmea("GPRMC,123519,V,4807.038,N,01131.000,E,022.4,084.4,230394,,"),
                nmea("GPRMC,123519,A,4807.038,N,18131.000,E,022.4,084.4,230394,,"),
                nmea("GPRMC,123519,A,4860.038,N,01131.000,E,022.4,084.4,230394,,"),
                nmea("GPRMC,123519,A,4807.038,N,01131.000,E,022.4,084.4,310294,,"),
                nmea("GPRMC,123519,A,4807.038,N,01131.000,E,022.4,084.4,,,"),
                gga.trimEnd(),
            )) assertNull(DstarGps.parse(bad, call))
    }

    @Test
    fun gpsA() {
        val line = "\$\$CRCDCFB,CT1TEST-9>APDPRS,DSTAR*:!4110.00N/00836.00W>090/012/A=000100\r"
        val fix = assertNotNull(DstarGps.parse(line, call))
        assertEquals(41 + 10 / 60.0, fix.latitude, 1e-8)
        assertEquals(-8.6, fix.longitude, 1e-8)
        assertEquals(12.0, fix.speedKnots)
        assertEquals(90.0, fix.course)
        assertEquals(30.48, fix.altitudeMeters)
        assertNull(DstarGps.parse(line.dropLast(1), call))
        assertNull(DstarGps.parse(line, "CT2XYZ"))
        assertNull(DstarGps.parse(line.replace("000100", "000200"), call))
    }

    @Test
    fun textOrderingAndCallReset() {
        val data = DstarSlowData()
        val messages = mutableListOf<String>()
        fun slot(n: Int, bytes: ByteArray) {
            data.accept(n, bytes, call, messages::add) { error("Unexpected fix") }
        }
        fun cycle(order: List<Int>, drop: Int = -1) {
            slot(0, ByteArray(3))
            var n = 1
            for (id in order) {
                val block =
                    byteArrayOf((0x40 + id).toByte()) +
                        "ABCDEFGHIJKLMNOPQRST".substring(5 * id, 5 * id + 5).toByteArray()
                if (n != drop) slot(n, block.copyOfRange(0, 3))
                n++
                slot(n++, block.copyOfRange(3, 6))
            }
            while (n <= 20) slot(n++, ByteArray(3) { 0x66 })
        }
        cycle(listOf(0, 1, 2))
        cycle(listOf(0, 2, 1, 3))
        cycle(listOf(0, 1, 2, 3), 3)
        assertTrue(messages.isEmpty())
        repeat(2) { cycle(listOf(0, 1, 2, 3)) }
        assertEquals(listOf("ABCDEFGHIJKLMNOPQRST"), messages)
        data.reset()
        cycle(listOf(0, 1, 2, 3))
        assertEquals(2, messages.size)
    }

    @Test
    fun positionsAcrossSuperframes() {
        val data = DstarSlowData()
        val results = mutableListOf<DstarFix>()
        fun stream(lines: String) {
            data.reset()
            var slot = 0
            fun send(bytes: ByteArray) {
                data.accept(slot++, bytes, call, { error("Unexpected text") }, results::add)
            }
            for (part in lines.chunked(5)) {
                if (slot == 0) send(ByteArray(3))
                val b =
                    byteArrayOf((0x30 + part.length).toByte()) + part.padEnd(5, 'f').toByteArray()
                send(b.copyOfRange(0, 3))
                send(b.copyOfRange(3, 6))
                if (slot == 21) slot = 0
            }
        }
        stream(gga + rmc)
        assertEquals(listOf("GGA", "RMC"), results.map { it.kind })
        stream(gga.drop(2) + rmc.replace("*6A", "*00"))
        assertEquals(2, results.size)
        val tracks = ReceivedTargetReducer()
        val src = IqClock("radio", "call", 250000, 433000000)
        val r = DstarPositionReport(src, 200, 0, call.trim(), results[0])
        tracks.accept(r)
        tracks.accept(r.copy(observedSample = 400))
        assertEquals(1, tracks.snapshot().single().trail.size)
        assertEquals("dstar:CT1TEST", tracks.snapshot().single().id)
        tracks.accept(r.copy(observedSample = 500, fix = r.fix.copy(gpsTime = "123520")))
        assertEquals(1, tracks.snapshot().single().trail.size)
        assertEquals(500L, tracks.snapshot().single().position?.sample)
        tracks.clear("dstar")
        assertTrue(tracks.snapshot().isEmpty())
    }
}
