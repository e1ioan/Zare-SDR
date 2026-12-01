package dev.carpathian.sdr

import androidx.lifecycle.compose.collectAsStateWithLifecycle

/** User-intent boundary. Internal cleanup/drain/restore does not go through this gate. */
internal enum class RadioUserCommand {
    CHANGE_RADIO,
    AUDIO_LEVEL,
    STOP,
    VIEW,
}

internal class RadioUserCommands(private val locked: () -> Boolean) {
    fun allows(command: RadioUserCommand = RadioUserCommand.CHANGE_RADIO): Boolean =
        command != RadioUserCommand.CHANGE_RADIO || !locked()

    fun run(
        command: RadioUserCommand = RadioUserCommand.CHANGE_RADIO,
        action: () -> Unit,
    ): Boolean {
        if (!allows(command)) return false
        action()
        return true
    }

    fun requireUnlocked() = check(allows()) { "Radio locked. Hold the lock control to unlock." }
}

@androidx.compose.runtime.Composable
internal fun radioControlsUnlocked(): Boolean {
    val state = RadioService.radio.state.collectAsStateWithLifecycle()
    return !state.value.tuningLocked
}
