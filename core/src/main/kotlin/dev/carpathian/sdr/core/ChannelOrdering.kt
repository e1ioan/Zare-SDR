package dev.carpathian.sdr.core

/**
 * Global channel identity order; zones retain their independent memberships/order. Missing IDs may
 * remain in preferences so delete/Undo restores their position.
 */
object ChannelOrdering {
    fun apply(channels: List<Channel>, ids: List<String>): List<Channel> {
        if (ids.isEmpty()) return channels
        val rank = ids.withIndex().associate { it.value to it.index }
        return channels.sortedWith(
            compareBy<Channel> { rank[it.id] ?: Int.MAX_VALUE }
                .thenBy { it.freqHz }
                .thenBy { it.id }
        )
    }

    fun reorder(
        all: List<Channel>,
        ids: List<String>,
        subset: Set<String>,
        order: List<String>,
    ): List<String> {
        require(
            order.size == subset.size &&
                order.toSet() == subset &&
                order.distinct().size == order.size
        ) {
            "Channel list changed; try again"
        }
        require(subset.all { id -> all.any { it.id == id } }) { "Channel list changed; try again" }
        val base =
            if (ids.isEmpty()) all.map { it.id }
            else ids.distinct() + all.map { it.id }.filter { it !in ids }
        var at = 0
        return base.map { if (it in subset) order[at++] else it }.also { require(it.size <= 10000) }
    }
}
