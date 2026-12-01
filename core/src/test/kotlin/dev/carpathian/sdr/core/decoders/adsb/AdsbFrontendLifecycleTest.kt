package dev.carpathian.sdr.core.decoders.adsb

import dev.carpathian.sdr.core.decoders.IqClock
import kotlin.test.*
import org.junit.Test

class AdsbFrontendLifecycleTest {
    private val clock = IqClock("ownership", "0", 2048000, 1090000000)

    @Test
    fun closesOnGapSourceReplacementFinishAndRejectsInvalidInputAtomically() {
        var starts = 0
        var closes = 0
        val engine = AdsbIqEngine { _, _, _ ->
            starts++
            object : AdsbFrontend {
                override fun process(iq: ByteArray, count: Int) = 0L

                override fun finish() = 0L

                override fun close() {
                    closes++
                }
            }
        }
        engine.process(ByteArray(64), 32, 0, clock)
        assertEquals(1, starts)
        assertEquals(0, closes)
        assertFailsWith<IllegalArgumentException> { engine.process(ByteArray(2), 32, 32, clock) }
        assertEquals(0, closes)
        engine.process(ByteArray(64), 32, 64, clock)
        assertEquals(2, starts)
        assertEquals(1, closes)
        engine.process(ByteArray(64), 32, 96, clock.copy(segmentId = "1"))
        assertEquals(3, starts)
        assertEquals(2, closes)
        engine.finish()
        assertEquals(3, closes)
        engine.close()
        assertEquals(3, closes)
    }

    @Test
    fun callbackAcceptanceUsesOriginalParityTrustAndResetsOnSourceChange() {
        val trusted = ModeSFrame.fromHex("8D4840D6202CC371C32CE0576098").copyBytes()
        val ap = byteArrayOf(0x20, 0, 0, 0, 0, 0, 0)
        val parity = ModeSFrame.crc(ap) xor 0x4840d6
        for (i in 0..2) ap[4 + i] = (parity ushr (16 - 8 * i)).toByte()
        val decisions = mutableListOf<Boolean>()
        val engine = AdsbIqEngine { _, first, accept ->
            var block = 0
            object : AdsbFrontend {
                override fun process(iq: ByteArray, count: Int): Long {
                    val packet = if (block == 1) trusted else ap
                    val at = first + block++ * 32
                    decisions.add(accept(packet, at, at + count - 1))
                    return 1
                }

                override fun finish() = 0L

                override fun close() {}
            }
        }
        val out =
            (0..2)
                .flatMap { engine.process(ByteArray(64), 32, it * 32L, clock) }
                .filterIsInstance<AdsbEvent.Frame>()
        assertEquals(listOf(false, true, true), decisions)
        assertEquals(listOf("CRC", "AP-known-ICAO"), out.map { it.decoded.parity })
        assertEquals(1L, engine.unverifiedParity)
        assertEquals(2L, engine.frames)
        engine.process(ByteArray(64), 32, 0, clock.copy(segmentId = "1"))
        assertFalse(decisions.last())
        assertEquals(2L, engine.unverifiedParity)
        engine.close()
    }
}
