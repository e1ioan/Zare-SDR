package dev.carpathian.sdr

import dev.carpathian.sdr.core.decoders.voice.*

internal data class DmrCallIdentity(
    val source: VoiceSource,
    val revision: Long,
    val activity: Long,
)

internal fun VoiceCallEvent.identity() = DmrCallIdentity(source, call.revision, call.activityId)

internal data class DmrCallRecord(
    val identity: DmrCallIdentity,
    val call: VoiceCall,
    val receivedAtMillis: Long,
    val start: VoiceCallEvent?,
    val latest: VoiceCallEvent,
    val active: Boolean,
    val end: VoiceCallEvent? = null,
    val incomplete: Boolean = false,
    val resumptions: Int = 0,
) {
    val sourceUtcMillis: Long?
        get() = start?.let { it.source.clock.utcMillis(it.sample) }

    val displayMillis: Long
        get() = sourceUtcMillis ?: receivedAtMillis
}

internal data class DmrCallTimelineSnapshot(
    val calls: List<DmrCallRecord> = emptyList(),
    val lostEvents: Long = 0,
)

/** Receives a copy of the automatic recorder's already-drained journal. Never drains the host. */
internal class DmrCallTimeline(private val continuationWindowMillis: Long = 1000) {
    init {
        require(continuationWindowMillis in 0..60000)
    }

    private val calls = LinkedHashMap<DmrCallIdentity, DmrCallRecord>()
    private var lost = 0L
    private var lastSequence = 0L
    private var cached = DmrCallTimelineSnapshot()

    @Synchronized
    fun accept(batch: VoiceCallEventBatch, receivedAtMillis: Long): DmrCallTimelineSnapshot {
        val gap = batch.lostEvents != lost
        lost = batch.lostEvents
        if (gap) {
            // A missing terminator/identity change must never be hidden by history grouping.
            calls.replaceAll { _, record ->
                if (record.active || record.end?.reason == VoiceCallEventReason.TIMEOUT)
                    record.copy(incomplete = true)
                else record
            }
        }
        batch.events.forEach { event ->
            if (event.sequence <= lastSequence) return@forEach
            lastSequence = event.sequence
            val nativeId = event.identity()
            val existing = calls.entries.firstOrNull { it.value.latest.identity() == nativeId }
            // A late event for the original activity cannot overwrite its continued history row.
            if (existing == null && nativeId in calls) return@forEach
            val candidate =
                if (existing == null && !gap && event.kind == VoiceCallEventKind.START)
                    calls.entries
                        .lastOrNull { it.value.call.slot == event.call.slot }
                        ?.takeIf { it.value.canContinueWith(event, continuationWindowMillis) }
                else null
            val previous = existing?.value ?: candidate?.value
            val id = previous?.identity ?: nativeId
            val start = previous?.start ?: event.takeIf { it.kind == VoiceCallEventKind.START }
            calls[id] =
                DmrCallRecord(
                    id,
                    event.call,
                    previous?.receivedAtMillis ?: receivedAtMillis,
                    start,
                    event,
                    event.kind != VoiceCallEventKind.END,
                    event.takeIf { it.kind == VoiceCallEventKind.END },
                    gap || previous?.incomplete == true || start == null,
                    (previous?.resumptions ?: 0) + if (candidate != null) 1 else 0,
                )
        }
        val active = batch.active.associateBy { it.identity() }
        calls.toMap().forEach { (id, record) ->
            if (record.active && record.latest.identity() !in active)
                calls[id] =
                    record.copy(
                        active = false,
                        incomplete = record.incomplete || record.end == null,
                    )
        }
        active.forEach { (id, event) ->
            val entry = calls.entries.firstOrNull { it.value.latest.identity() == id }
            val previous = entry?.value
            if (previous == null && event.sequence > lastSequence)
                calls[id] =
                    DmrCallRecord(
                        id,
                        event.call,
                        receivedAtMillis,
                        event.takeIf { it.kind == VoiceCallEventKind.START },
                        event,
                        true,
                        incomplete = event.kind != VoiceCallEventKind.START || gap,
                    )
            else if (previous != null && event.sequence > previous.latest.sequence)
                calls[previous.identity] =
                    previous.copy(
                        call = event.call,
                        latest = event,
                        active = true,
                        incomplete = previous.incomplete || gap,
                    )
        }
        lastSequence = maxOf(lastSequence, batch.active.maxOfOrNull { it.sequence } ?: 0L)
        // At most 100 completed activities plus the two protocol slots.
        while (calls.values.count { !it.active } > 100) calls.remove(
            calls.entries.first { !it.value.active }.key
        )
        val next = DmrCallTimelineSnapshot(calls.values.toList().asReversed(), lost)
        if (next != cached) cached = next
        return cached
    }

    @Synchronized
    fun clearHistory(): DmrCallTimelineSnapshot {
        calls.entries.removeAll { !it.value.active }
        cached = DmrCallTimelineSnapshot(calls.values.toList().asReversed(), lost)
        return cached
    }
}

internal fun DmrCallRecord.isCurrent(state: VoiceSnapshot): Boolean =
    active &&
        state.enabled &&
        !state.finished &&
        state.failure == null &&
        identity.source == state.source &&
        identity.revision == state.revision
