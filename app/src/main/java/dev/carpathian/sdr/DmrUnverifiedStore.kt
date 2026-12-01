package dev.carpathian.sdr

import dev.carpathian.sdr.core.decoders.voice.VoiceUnverifiedFrame

/**
 * Independent process-session review history. No verified store, map reducer or unread dependency.
 */
internal class DmrUnverifiedStore {
    private val rows = ArrayDeque<VoiceUnverifiedFrame>()
    private var epoch = 0L

    @Synchronized fun epoch(): Long = epoch

    @Synchronized
    fun accept(frame: VoiceUnverifiedFrame, expectedEpoch: Long) {
        if (expectedEpoch != epoch) return
        if (rows.size == 100) rows.removeFirst()
        rows.addLast(frame)
    }

    @Synchronized fun snapshot(): List<VoiceUnverifiedFrame> = rows.reversed()

    @Synchronized
    fun clear() {
        ++epoch
        rows.clear()
    }
}
