package dev.carpathian.sdr

import dev.carpathian.sdr.core.*
import org.junit.Assert.*
import org.junit.Test

class AcarsIntegrationTest {
    @Test
    fun explicitProfileUsesAmAndActivationFollowsTuningUndo() {
        val previous =
            StationPreset(
                "test",
                "Test",
                RadioConfig(100000000, 1024000, 14),
                ReceiverSettings(DemodMode.WFM),
            )
        val profile = decoderProfile(previous, "ACARS", 131550000)
        assertEquals(DemodMode.AM, profile.receiver.mode)
        assertEquals(10000, profile.receiver.amBandwidthHz)
        assertTrue(decoderSupports("ACARS", profile.decoderTuning()))
        assertFalse(decoderSupports("ACARS", profile.decoderTuning().copy(amBandwidthHz = 6000)))
        var acars = false
        var aprs = true
        val selection =
            DecoderSelection(
                mapOf(
                    "ACARS" to DecoderSwitch({ acars }, { acars = it }),
                    "APRS" to DecoderSwitch({ aprs }, { aprs = it }),
                )
            )
        selection.setEnabled("ACARS", true, profile.decoderTuning())
        assertTrue(acars)
        assertFalse(aprs)
        val saved = selection.snapshot()
        selection.receiverChanged(profile.decoderTuning().copy(frequencyHz = 131575000))
        assertFalse(acars)
        selection.restoreSession(saved, profile.decoderTuning())
        assertTrue(acars)
        selection.preparePlayback("ACARS")
        selection.pcmSourceStarted()
        assertTrue(selection.snapshot()!!.pcm)
    }
}
