package dev.carpathian.sdr

import dev.carpathian.sdr.core.decoders.voice.VoiceDataEvent

private fun dataIdentity(e: VoiceDataEvent) =
    "${e.source.clock.sourceId}|${e.source.clock.segmentId}|${e.source.channelHz}|${e.revision}|${e.sequence}|${e.last.sample}|${e.last.third}"

/** Process-session view acknowledgements. Bounded by retained results, independent per tab. */
internal class DmrUnread {
    private val seen = List(4) { mutableSetOf<String>() }
    private var visible: Pair<Long, Int>? = null
    private var token = 0L
    private var keys: List<Set<String>> = List(4) { emptySet() }

    @Synchronized
    fun update(messages: DmrMessageSnapshot, calls: DmrCallTimelineSnapshot): List<Int> {
        keys =
            listOf(
                calls.calls.map { it.identity.toString() }.toSet(),
                messages.messages.map(::dataIdentity).toSet(),
                messages.stations.map(::dataIdentity).toSet(),
                messages.locations.map { dataIdentity(it.event) }.toSet(),
            )
        seen.forEachIndexed { i, set -> set.retainAll(keys[i]) }
        visible?.second?.let { seen[it].addAll(keys[it]) }
        return counts()
    }

    @Synchronized
    fun open(page: Int): Long {
        require(page in 0..3)
        val id = ++token
        visible = id to page
        seen[page].addAll(keys[page])
        return id
    }

    @Synchronized
    fun close(id: Long) {
        if (visible?.first == id) visible = null
    }

    @Synchronized
    fun counts(): List<Int> = keys.mapIndexed { i, entries -> entries.count { it !in seen[i] } }
}
