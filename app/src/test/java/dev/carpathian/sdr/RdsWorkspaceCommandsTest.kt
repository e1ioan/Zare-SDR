package dev.carpathian.sdr

import org.junit.Assert.*
import org.junit.Test

class RdsWorkspaceCommandsTest {
    @Test
    fun explicitSwitchDelegatesToSharedDecoderAction() {
        val changes = mutableListOf<Boolean>()
        assertNull(applyRdsWorkspaceEnabled(true, RadioUserCommands { false }, changes::add))
        assertNull(applyRdsWorkspaceEnabled(false, RadioUserCommands { false }, changes::add))
        assertEquals(listOf(true, false), changes)
    }

    @Test
    fun staleLockedControlCannotDispatchStart() {
        var locked = false
        var changed = false
        val commands = RadioUserCommands { locked }
        val click = { applyRdsWorkspaceEnabled(true, commands) { changed = true } }
        locked = true
        assertNotNull(click())
        assertFalse(changed)
    }

    @Test
    fun failedStartShowsOwnerError() {
        assertEquals(
            "No receiver",
            applyRdsWorkspaceEnabled(true, RadioUserCommands { false }) { error("No receiver") },
        )
    }

    @Test
    fun preparingTheCallbackDoesNotStartReception() {
        var starts = 0
        val click = { applyRdsWorkspaceEnabled(true, RadioUserCommands { false }) { starts++ } }
        assertEquals(0, starts)
        click()
        assertEquals(1, starts)
    }
}
