package dev.carpathian.sdr

import dev.carpathian.sdr.core.AcquisitionSession
import dev.carpathian.sdr.core.BorrowedIqBlock
import dev.carpathian.sdr.core.RadioConfig
import dev.carpathian.sdr.core.ReceiverInput
import dev.carpathian.sdr.core.SampleFormat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Wp1ToneSourceTest {
    @Test
    fun syntheticCs16DoesNotUpdateCu8RateOrGainControls() {
        val running = RadioState(running = true)
        assertTrue(running.usesCu8Controls)
        assertFalse(running.copy(iqFormat = SampleFormat.CS16_LE).usesCu8Controls)
        assertFalse(running.copy(rsp = true).usesCu8Controls)
        assertFalse(running.copy(running = false).usesCu8Controls)
    }

    @Test(timeout = 2_000)
    fun syntheticCs16PreservesItsClockAndSignedLittleEndianSamples() {
        val source = Wp1ToneSource(125_000_000)
        val config = RadioConfig(125_000_000, Wp1ToneSource.RATE)
        var blocks = 0
        AcquisitionSession(source, config, ReceiverInput.WP1_CS16).use { session ->
            session.stream(
                object : AcquisitionSession.Listener {
                    override fun onReady(description: String) {}

                    override fun onBlock(block: BorrowedIqBlock) {
                        assertEquals(SampleFormat.CS16_LE, block.format)
                        assertEquals(Wp1ToneSource.BLOCK_COMPLEX, block.complexCount)
                        assertEquals(
                            blocks.toLong() * Wp1ToneSource.BLOCK_COMPLEX,
                            block.firstComplexSample,
                        )
                        assertNull(block.discontinuity)
                        if (blocks == 0) {
                            val i =
                                (block.bytes[0].toInt() and 255) or (block.bytes[1].toInt() shl 8)
                            assertEquals(10650, i)
                            assertEquals(0, block.bytes[2].toInt())
                            assertEquals(0, block.bytes[3].toInt())
                        }
                        if (++blocks == 8) session.close()
                    }
                }
            )
            assertEquals(0L, session.rejectedBlocks)
        }
        assertEquals(8, blocks)
    }
}
