package dev.carpathian.sdr

import dev.carpathian.sdr.core.*
import org.junit.Assert.*
import org.junit.Test

class ReceiverUsabilityTest {
    @Test
    fun lockedCommandsReadCurrentStateRatherThanCapturingAdmission() {
        var locked = false
        val commands = RadioUserCommands { locked }
        var applied = 0
        val staleSheetApply = { commands.run { applied++ } }
        assertTrue(staleSheetApply())
        locked = true
        assertFalse(staleSheetApply())
        assertEquals(1, applied)
        assertTrue(runCatching { commands.requireUnlocked() }.isFailure)
        locked = false
        assertTrue(staleSheetApply())
    }

    @Test
    fun audioStopAndViewingRemainAvailableWhenLocked() {
        val commands = RadioUserCommands { true }
        assertFalse(commands.allows())
        for (kind in
            listOf(RadioUserCommand.AUDIO_LEVEL, RadioUserCommand.STOP, RadioUserCommand.VIEW)) {
            var called = false
            assertTrue(commands.run(kind) { called = true })
            assertTrue(called)
        }
    }

    @Test
    fun shortHoldsCancelAndChangedStateCannotToggle() {
        val hold = RadioLockHold()
        hold.begin(false, 100)
        assertFalse(hold.commit(false, 1099))
        hold.cancel()
        assertFalse(hold.commit(false, 2000))
        hold.begin(false, 3000)
        assertFalse(hold.commit(true, 4000))
        hold.cancel()
        assertFalse(hold.commit(false, 5000))
    }

    @Test
    fun completeHoldCommitsOnlyOnceAndWorksForUnlock() {
        for (locked in listOf(false, true)) {
            val hold = RadioLockHold()
            hold.begin(locked, 100)
            assertTrue(hold.commit(locked, 1100))
            assertFalse(hold.commit(locked, 2100))
        }
    }

    @Test
    fun batteryNormalizesReportedScaleAndKeepsUnknownUnknown() {
        assertEquals(50, PhoneBattery.reading(100, 200, 2).percent)
        assertTrue(PhoneBattery.reading(100, 200, 2).charging)
        assertNull(PhoneBattery.reading(-1, 100, 3).percent)
        assertNull(PhoneBattery.reading(101, 100, 3).percent)
        assertNull(PhoneBattery.reading(10, 0, 3).percent)
        assertFalse(PhoneBattery.reading(30, 100, 3).charging)
    }

    @Test
    fun groupedMenuContainsEachExistingDecoderExactlyOnce() {
        val ids = decoderMenuGroups.flatMap { it.ids }
        assertEquals(decoderOrder.toSet(), ids.toSet())
        assertEquals(ids.size, ids.distinct().size)
        assertEquals(6, decoderMenuGroups.size)
        assertFalse(ids.contains("VDL2"))
    }

    @Test
    fun snapshotRetainsLazyGainHandlingFromActivity() {
        val state = RadioState(running = true, config = RadioConfig(145_000_000, 1_024_000, 7))
        val preset =
            currentReceiverPreset(
                state,
                145_010_000,
                2_000_000,
                true,
                "not parsed",
                2f,
                -90f,
                true,
                1000,
            )
        assertEquals(state.config.gainIndex, preset.radio.gainIndex)
        assertEquals(145_010_000L, preset.radio.frequencyHz)
    }

    @Test
    fun playbackAdmissionCannotEnableDecoderWhileLocked() {
        var enabled = false
        val selection =
            DecoderSelection(
                mapOf("APRS" to DecoderSwitch({ enabled }, { enabled = it })),
                userPlaybackAllowed = { false },
            )
        assertTrue(runCatching { selection.preparePlayback("APRS") }.isFailure)
        assertFalse(enabled)
        assertNull(selection.active.value)
    }
}
