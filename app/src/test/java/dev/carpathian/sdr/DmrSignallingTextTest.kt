package dev.carpathian.sdr

import dev.carpathian.sdr.core.decoders.IqClock
import dev.carpathian.sdr.core.decoders.voice.*
import org.junit.Assert.*
import org.junit.Test

class DmrSignallingTextTest {
    @Test
    fun idleStatusUsesInputTimeAndYieldsToAcquiredCalls() {
        val id =
            DmrIdleObservation(1, 3, 101, 101, VoiceDataPosition(10), VoiceDataPosition(6_000_010))
        VoiceHost({ _, _, _ -> error("unused") }).use { h ->
            val fresh =
                h.snapshot()
                    .copy(
                        enabled = true,
                        source =
                            VoiceSource(IqClock("test", "one", 2_000_000, 438475000), 438475000),
                        nextComplexSample = 6_002_000,
                        signalling = DmrSignalling(id, null, null),
                    )
            assertEquals("Repeater active · CC1 · both slots idle", dmrSignalHeadline(fresh, false))
            assertEquals(
                "Last heard · CC1 · both slots idle",
                dmrSignalHeadline(fresh.copy(finished = true), false),
            )
            assertEquals(
                "Last heard · CC1 · both slots idle",
                dmrSignalHeadline(fresh.copy(nextComplexSample = 7_000_010), false),
            )
            assertNull(dmrSignalHeadline(fresh, true))
            assertNull(dmrSignalHeadline(fresh.copy(enabled = false), false))
        }
        assertTrue(id.possibleBeacon)
        assertFalse(id.copy(slotMask = 2, slot1Bursts = 0).possibleBeacon)
        assertFalse(id.copy(slot1Bursts = 1, slot2Bursts = 1).possibleBeacon)
        assertTrue(
            DmrShortControl(1, 0x1891234, VoiceDataPosition(1))
                .description()
                .contains("TS1 group voice · TS2 individual voice")
        )
    }
}
