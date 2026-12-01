package dev.carpathian.sdr

import dev.carpathian.sdr.channels.ChannelOrderPreferences
import dev.carpathian.sdr.core.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class ChannelOrderPreferencesTest {
    private fun prefs() =
        RuntimeEnvironment.getApplication().getSharedPreferences("channel-order-test", 0).also {
            it.edit().clear().commit()
        }

    private fun catalog() =
        ChannelCatalog(
            listOf(
                Channel("a", "A", 144000000, DemodMode.NFM, 12500),
                Channel("b", "B", 145000000, DemodMode.NFM, 12500, favorite = true),
                Channel("c", "C", 146000000, DemodMode.NFM, 12500, favorite = true),
            ),
            listOf(ChannelZone("z", "Zone", 0)),
            listOf(ZoneLink("z", "a", 1), ZoneLink("z", "c", 0)),
            true,
        )

    @Test
    fun allAndFavoriteOrderPersistWhileCustomZoneRemainsIndependent() {
        val prefs = prefs()
        val catalog = catalog()
        val store = ChannelOrderPreferences(prefs)
        store.reorder(catalog, null, listOf("c", "b", "a"))
        val restored = ChannelOrderPreferences(prefs)
        assertEquals(listOf("c", "b", "a"), restored.visible(catalog, null).map { it.id })
        assertEquals(listOf("c", "b"), restored.visible(catalog, "favorites").map { it.id })
        assertEquals(listOf("c", "a"), restored.visible(catalog, "z").map { it.id })
        restored.frequencyOrder()
        assertEquals(listOf("a", "b", "c"), restored.visible(catalog, null).map { it.id })
    }

    @Test
    fun deletionUndoRestoresOriginalPositionAndStaleOrdersAreRejected() {
        val store = ChannelOrderPreferences(prefs())
        val catalog = catalog()
        store.reorder(catalog, null, listOf("c", "a", "b"))
        assertEquals(
            listOf("c", "b"),
            store
                .visible(catalog.copy(channels = catalog.channels.filter { it.id != "a" }), null)
                .map { it.id },
        )
        assertEquals(listOf("c", "a", "b"), store.visible(catalog, null).map { it.id })
        try {
            store.reorder(catalog, null, listOf("c", "b"))
            fail("Must reject stale membership")
        } catch (_: IllegalArgumentException) {}
        assertEquals(listOf("c", "a", "b"), store.visible(catalog, null).map { it.id })
    }
}
