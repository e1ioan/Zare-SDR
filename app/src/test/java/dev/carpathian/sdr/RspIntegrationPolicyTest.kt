package dev.carpathian.sdr

import dev.carpathian.sdr.core.*
import org.junit.Assert.*
import org.junit.Test

class RspIntegrationPolicyTest {
    @Test
    fun eligibilityIsIndependentOfWireEncoding() {
        val tuning =
            RadioState(
                    rsp = true,
                    running = true,
                    iqFormat = SampleFormat.CS16_LE,
                    config = RadioConfig(100000000, 2000000),
                )
                .decoderTuning()
        assertEquals(SampleFormat.CS16_LE, tuning.format)
        for (id in decoderOrder) assertEquals(
            id,
            decoderSupports(id, tuning),
            decoderSupports(id, tuning.copy(format = SampleFormat.CU8)),
        )
        assertTrue(decoderSupports("RDS", tuning))
        assertFalse(decoderSupports("ADSB", tuning))
    }

    @Test
    fun fmAndNfmPresetsRetuneWithoutRtlRateGainRestart() {
        val events = mutableListOf<String>()
        val actions =
            ReceiverPresetActions(
                { hz, force -> events.add("tune:$hz:$force") },
                { events.add("view") },
                { events.add("pending") },
                { events.add("stop") },
                { events.add("launch") },
            )
        val current =
            RadioState(
                rsp = true, running = true, config = RadioConfig(90000000, 2000000),
                sourceCapabilities = RspSource.CAPABILITIES,
            )
        val preset =
            StationPreset("fm", "FM", RadioConfig(91500000, 2000000, 14), ReceiverSettings())
        actions.restore(current, preset, "recall")
        assertEquals(listOf("tune:91500000:true", "view"), events)
        events.clear()
        actions.restore(current, preset.copy(receiver = ReceiverSettings(DemodMode.NFM)), "recall")
        assertEquals(listOf("tune:91500000:true", "view"), events)
        assertTrue(
            decoderReconfigurationAllowed(current, false, false)
        ) // FM channel recall remains available
    }
}
