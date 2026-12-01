package dev.carpathian.sdr

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.carpathian.sdr.core.CenteredTuning

/**
 * Bounded navigation checkpoints, separate from persistent band memories. A gesture records its
 * initial state once; source changes invalidate history. Peek/commit lets a rejected restore leave
 * its checkpoint intact.
 */
class TuningUndo(private val capacity: Int = 20) {
    init {
        require(capacity in 1..100)
    }

    private var entries by mutableStateOf<List<SavedRadioSession>>(emptyList())
    private var context: String? = null
    private var lastGesture: Long? = null
    val available
        get() = entries.isNotEmpty()

    fun bind(source: String) {
        if (context != source) {
            context = source
            entries = emptyList()
            lastGesture = null
        }
    }

    fun remember(value: SavedRadioSession, gesture: Long? = null) {
        if (gesture != null && gesture == lastGesture) return
        lastGesture = gesture
        val checkpoint = value.copy(destination = "Radio")
        if (entries.lastOrNull() != checkpoint) entries = (entries + checkpoint).takeLast(capacity)
    }

    fun peek(): SavedRadioSession? = entries.lastOrNull()

    fun commit(expected: SavedRadioSession) {
        if (entries.lastOrNull() == expected) {
            entries = entries.dropLast(1)
            lastGesture = null
        }
    }
}

/**
 * Captured IQ/test sources can restore only an in-span channel at their own acquisition rate/gain.
 * Undo never changes the source or starts playback.
 */
internal fun undoFitsSource(value: SavedRadioSession, state: RadioState): Boolean {
    if (!state.running || (!state.replay && !state.simulated)) return true
    val p = value.preset
    return p.radio.sampleRate == state.config.sampleRate &&
        p.radio.gainIndex == state.config.gainIndex &&
        CenteredTuning.fits(
            p.radio.frequencyHz - state.config.frequencyHz,
            state.config.sampleRate,
            p.zoom,
        )
}
