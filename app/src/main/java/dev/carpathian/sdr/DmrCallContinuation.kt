package dev.carpathian.sdr

import dev.carpathian.sdr.core.decoders.voice.*

/** History grouping only: never changes native activity IDs, crypto state or recorder events. */
internal fun DmrCallRecord.canContinueWith(event: VoiceCallEvent, windowMillis: Long): Boolean {
    val boundary = end ?: return false
    if (
        windowMillis !in 1..60000 ||
            active ||
            incomplete ||
            start == null ||
            boundary.reason != VoiceCallEventReason.TIMEOUT ||
            event.kind != VoiceCallEventKind.START ||
            identity.source != event.source ||
            identity.revision != event.call.revision
    )
        return false
    val before = call
    val after = event.call
    // Unknown metadata is not evidence of the same call. Input-form/slot transitions are
    // boundaries.
    if (
        before.slotKnown != after.slotKnown ||
            before.slot != after.slot ||
            before.inputKind != after.inputKind ||
            before.radio == null ||
            before.radio != after.radio ||
            before.destination == null ||
            before.destination != after.destination ||
            before.color == null ||
            before.color != after.color ||
            before.group == null ||
            before.group != after.group ||
            before.privacy == VoicePrivacy.UNKNOWN ||
            before.privacy != after.privacy
    )
        return false
    if (
        before.privacy == VoicePrivacy.PROTECTED &&
            (before.algorithm == null ||
                before.keyId == null ||
                before.algorithm != after.algorithm ||
                before.keyId != after.keyId)
    )
        return false
    // Source IQ time, not delivery/wall time: replay speed and worker batching cannot merge calls.
    if (event.sample < boundary.sample || event.third !in 0..2 || boundary.third !in 0..2)
        return false
    val samples = event.sample - boundary.sample
    val rate = event.source.clock.sampleRate.toLong()
    val limit = windowMillis * rate
    if (samples > limit / 1000 + 1) return false // Bound multiplication even near Long.MAX_VALUE.
    val thirds = samples * 3 + event.third - boundary.third
    return thirds >= 0 && thirds * 1000 <= limit * 3
}
