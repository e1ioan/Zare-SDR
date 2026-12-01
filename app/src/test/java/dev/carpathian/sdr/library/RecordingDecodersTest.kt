package dev.carpathian.sdr.library

import dev.carpathian.sdr.core.AssetKind
import dev.carpathian.sdr.decoderLabel
import dev.carpathian.sdr.decoderOrder
import org.junit.Assert.*
import org.junit.Test

class RecordingDecodersTest {
    @Test
    fun iqOffersEveryBuiltInDecoderIncludingDmrAndRds() {
        val ids = recordingDecoderIds(AssetKind.IQ)
        assertEquals(decoderOrder, ids)
        assertTrue("DMR" in ids)
        assertTrue("M17" in ids)
        assertTrue("YSF" in ids)
        assertTrue("DSTAR" in ids)
        assertEquals("D-STAR · Digital voice", decoderLabel("DSTAR"))
        assertFalse("DSTAR" in recordingDecoderIds(AssetKind.AUDIO))
        assertTrue("RDS" in ids)
        assertEquals("DMR · Digital voice and data", decoderLabel("DMR"))
    }

    @Test
    fun wavOffersOnlyPcmDecoders() {
        assertEquals(listOf("ACARS", "APRS", "SSTV"), recordingDecoderIds(AssetKind.AUDIO))
    }
}
