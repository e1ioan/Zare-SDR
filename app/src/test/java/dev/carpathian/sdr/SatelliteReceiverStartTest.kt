package dev.carpathian.sdr

import dev.carpathian.sdr.core.*
import dev.carpathian.sdr.core.satellite.*
import org.junit.Assert.*
import org.junit.Test

class SatelliteReceiverStartTest {
    private val profile = SatelliteProfile(label = "SSTV", downlinkHz = 437550000, decoder = "SSTV")
    private val request =
        SatelliteReceiverStart(SatelliteEntry(25544, "ISS"), profile, true, null, 0, 7)
    private val stopped = RadioState(receiver = profile.receiver())

    @Test
    fun tuneUsesTheTargetModesPassbandAndDecoderResult() {
        val p = profile
        val rate = 6_144_000
        val mode =
            QualifiedMode(
                "wide",
                1L..2_000_000_000L,
                rate,
                tunerFilterBandwidthHz = p.bandwidthHz - 1,
            )
        val caps =
            Capabilities(
                "fixture",
                SampleFormat.CF32_LE,
                setOf(rate),
                mode.frequencyRangeHz,
                modeOverrides = listOf(mode),
            )
        assertTrue(satelliteRateIssue(caps, p, rate, false)!!.contains("bandwidth"))
        val wider = caps.copy(modeOverrides = listOf(mode.copy(tunerFilterBandwidthHz = 6_000_000)))
        assertNull(satelliteRateIssue(wider, p, rate, true))
        assertNotNull(satelliteRateIssue(wider, p, 8_192_000, false))
    }

    @Test
    fun stoppedTuneAndTuneWithDecoderAreAllowedWithoutConnectedCapabilities() {
        assertNull(satelliteStartIssue(stopped, false, profile, false))
        assertNull(satelliteStartIssue(stopped, false, profile, true))
        assertTrue(request.permitted(stopped, 7, false))
        // Flags on a stopped session describe its previous source, not a new live input.
        assertTrue(request.permitted(stopped.copy(replay = true), 7, false))
    }

    @Test
    fun lockRecordingsAndWavCannotStartSatelliteReception() {
        for (s in
            listOf(
                stopped.copy(tuningLocked = true),
                stopped.copy(capturing = true),
                stopped.copy(audioRecording = true),
                stopped.copy(audioFinalizing = true),
            )) {
            assertNotNull(satelliteStartIssue(s, false, profile, true))
            assertFalse(request.permitted(s, 7, false))
        }
        assertFalse(request.permitted(stopped, 7, true))
        assertNotNull(satelliteStartIssue(stopped, false, profile.copy(decoder = null), true))
    }

    @Test
    fun newerCommandsAnotherSourceOrChangedProfileCancelPendingCompletion() {
        assertFalse(request.permitted(stopped, 8, false))
        assertFalse(request.permitted(stopped, 7, false, currentPreparation = 1))
        assertFalse(request.permitted(stopped.copy(running = true), 7, false))
        assertFalse(
            request.permitted(stopped.copy(receiver = ReceiverSettings(DemodMode.AM)), 7, false)
        )
        assertTrue(request.copy(decoder = false).permitted(stopped, 7, false))
    }
}
