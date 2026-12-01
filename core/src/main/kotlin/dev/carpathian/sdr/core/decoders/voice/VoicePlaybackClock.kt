package dev.carpathian.sdr.core.decoders.voice

/**
 * Service-side scheduling only. Missing codec frames retain their time instead of compressing
 * speech. One pending frame; RF/decoder clocks never depend on the speaker or this clock.
 */
class VoicePlaybackClock {
    private var pending: VoiceDelivery? = null
    private var epoch = -1L
    private var call: Triple<Int, Long, Long>? = null
    private var originIndex = 0L
    private var originNanos = 0L
    private var lastIndex = -1L

    fun reset(value: Long) {
        pending = null
        epoch = value
        call = null
        lastIndex = -1L
    }

    fun hasPending() = pending != null

    fun next(value: Long, now: Long, poll: () -> VoiceDelivery?): VoiceDelivery? {
        if (epoch != value) reset(value)
        if (pending == null) pending = poll()
        val delivery = pending ?: return null
        if (delivery.epoch != value) {
            pending = null
            return null
        }
        val frame = delivery.frame
        val key = Triple(frame.call.slot, frame.call.callId, frame.call.revision)
        if (key != call || frame.pcmIndex <= lastIndex) {
            call = key
            originIndex = frame.pcmIndex
            originNanos = now
        }
        var due = originNanos + (frame.pcmIndex - originIndex) * 125_000L
        // A stalled output must not release a catch-up burst of old speech.
        if (now - due > 500_000_000L) {
            originIndex = frame.pcmIndex
            originNanos = now
            due = now
        }
        if (now < due) return null
        pending = null
        lastIndex = frame.pcmIndex
        return delivery
    }
}
