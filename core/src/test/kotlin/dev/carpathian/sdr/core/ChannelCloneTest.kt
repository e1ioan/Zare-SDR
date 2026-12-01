package dev.carpathian.sdr.core

import kotlin.test.*

class ChannelCloneTest {
    @Test
    fun copyHasIndependentIdentityAndPreservesAllSettings() {
        val c =
            Channel(
                "original",
                "Repeater",
                438475000,
                DemodMode.NFM,
                12500,
                notes = "Note",
                favorite = true,
                squelchDbfs = -40,
                gainIndex = 14,
                sampleRate = 2048000,
                agc = false,
                zoom = 8f,
                decoder = "DMR",
                dmrKeyRef = "key-ref",
            )
        val clone = c.cloneAsNew()
        assertNotEquals(c.id, clone.id)
        assertNotEquals(clone.id, c.cloneAsNew().id)
        assertEquals("Repeater (copy)", clone.name)
        assertEquals(c, clone.copy(id = c.id, name = c.name))
    }

    @Test
    fun nameLengthBoundaryDoesNotSplitSurrogatePair() {
        val c = Channel("original", "a".repeat(72) + "📡suffix", 438475000, DemodMode.NFM, 12500)
        val clone = c.cloneAsNew()
        assertTrue(clone.name.length <= 80)
        assertEquals("a".repeat(72) + " (copy)", clone.name)
    }
}
