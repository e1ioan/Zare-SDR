package dev.carpathian.sdr

import dev.carpathian.sdr.core.*
import org.junit.Assert.*
import org.junit.Test

class UsbMailboxClockTest {
    @Test
    fun gapIndicesAreForwardAndMalformedBlocksDoNotAdvanceClock() {
        val c = UsbMailboxClock()
        val b = ByteArray(8)
        assertNull(c.block(b, 8, 0).discontinuity)
        try {
            c.block(b, 3, 4)
            fail()
        } catch (_: IllegalArgumentException) {}
        val gap = c.block(b, 8, 12)
        assertEquals(12L, gap.firstComplexSample)
        assertTrue(gap.discontinuity!!.contains("8 complex"))
        assertEquals(8L, c.missingComplex)
        assertNull(c.block(b, 8, 16).discontinuity)
        try {
            c.block(b, 8, 12)
            fail()
        } catch (_: IllegalArgumentException) {}
    }

    @Test
    fun nativeMailboxGapsPassTheAcquisitionContractAndInitialLossIsExplicit() {
        val c = UsbMailboxClock()
        val received = mutableListOf<BorrowedIqBlock>()
        val source =
            object : SdrSource {
                override val capabilities =
                    Capabilities("USB clock fixture", sampleRates = setOf(1_024_000, 2_048_000))

                override fun stream(config: RadioConfig, listener: SdrSource.Listener) {
                    listener.onReady("ready")
                    for (first in listOf(8L, 12L, 24L)) listener.onBlock(
                        c.block(ByteArray(8), 8, first)
                    )
                }

                override fun tune(frequencyHz: Long) {}

                override fun close() {}
            }
        val session = AcquisitionSession(source, RadioConfig(1090000000, 2048000))
        session.stream(
            object : AcquisitionSession.Listener {
                override fun onReady(description: String) {}

                override fun onBlock(block: BorrowedIqBlock) {
                    received.add(block)
                }
            }
        )
        assertEquals(listOf(8L, 12L, 24L), received.map { it.firstComplexSample })
        assertEquals(2L, session.explicitDiscontinuities)
        assertEquals(16L, c.missingComplex)
        assertTrue(
            UsbMailboxStats.from(
                    longArrayOf(0, 30, 10, 12, 8, 8, 100, 200, 300, 196608, 1024, 32768, 1, 0)
                )
                .text()
                .contains("droppedComplex=196608")
        )
    }
}
