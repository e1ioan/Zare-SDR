package dev.carpathian.sdr

import dev.carpathian.sdr.core.*
import org.junit.Assert.*
import org.junit.Test

class AprsFrequencyTest {
    private val current =
        StationPreset(
            "current",
            "Current",
            RadioConfig(144_390_000, 1_024_000, 14),
            ReceiverSettings(DemodMode.NFM),
        )

    @Test
    fun enablingKeepsManuallyTunedFrequency() {
        assertEquals(144_390_000L, decoderProfile(current, "APRS").radio.frequencyHz)
        assertEquals(
            145_025_000L,
            decoderProfile(
                    current.copy(radio = current.radio.copy(frequencyHz = 145_025_000)),
                    "APRS",
                )
                .radio
                .frequencyHz,
        )
    }

    @Test
    fun regionalAndCustomProfilesUseRequestedFrequency() {
        for (hz in listOf(144_800_000L, 144_390_000L, 145_025_000L)) {
            val profile = decoderProfile(current, "APRS", hz)
            assertEquals(hz, profile.radio.frequencyHz)
            assertEquals(DemodMode.NFM, profile.receiver.mode)
            assertTrue(decoderSupports("APRS", profile.decoderTuning()))
        }
    }

    @Test
    fun entrySupportsBothDecimalSeparatorsWithoutLosingHertz() {
        assertEquals(144_390_000L, AprsFrequency.parse("144.390"))
        assertEquals(144_800_000L, AprsFrequency.parse("144,800"))
        assertEquals(145_025_001L, AprsFrequency.parse("145.025001"))
    }

    @Test
    fun malformedOrOutOfRangeRequestsAreRejected() {
        for (text in listOf("", "NaN", "-144.39", "0", "999999999999")) {
            assertTrue(text, runCatching { AprsFrequency.parse(text) }.isFailure)
        }
        assertTrue(runCatching { decoderProfile(current, "APRS", 0) }.isFailure)
    }
}
