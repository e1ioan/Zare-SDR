package dev.carpathian.sdr.core

import kotlin.test.*

class ChannelOrderingTest {
    private fun c(id: String, hz: Long, favorite: Boolean = false) =
        Channel(id, id, hz, DemodMode.NFM, 12500, favorite = favorite)

    @Test
    fun allReorderPreservesIdentityAndDeletionUndoPosition() {
        val all = listOf(c("a", 144000000), c("b", 145000000), c("c", 146000000))
        val order =
            ChannelOrdering.reorder(
                all,
                emptyList(),
                all.map { it.id }.toSet(),
                listOf("c", "a", "b"),
            )
        assertEquals(listOf("c", "a", "b"), ChannelOrdering.apply(all, order).map { it.id })
        assertEquals(
            listOf("c", "b"),
            ChannelOrdering.apply(all.filter { it.id != "a" }, order).map { it.id },
        )
        assertEquals(listOf("c", "a", "b"), ChannelOrdering.apply(all, order).map { it.id })
    }

    @Test
    fun favoriteSubsetMovesWithinGlobalSlotsWithoutChangingOtherChannels() {
        val all =
            listOf(
                c("a", 144000000),
                c("b", 145000000, true),
                c("c", 146000000),
                c("d", 147000000, true),
            )
        val order = ChannelOrdering.reorder(all, emptyList(), setOf("b", "d"), listOf("d", "b"))
        assertEquals(listOf("a", "d", "c", "b"), order)
        assertEquals(
            listOf("d", "b"),
            ChannelOrdering.apply(all.filter { it.favorite }, order).map { it.id },
        )
        assertFailsWith<IllegalArgumentException> {
            ChannelOrdering.reorder(all, order, setOf("b", "d"), listOf("b", "b"))
        }
    }
}
