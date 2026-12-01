package dev.carpathian.sdr

import dev.carpathian.sdr.core.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class EditableBandsTest {
    @After
    fun reset() {
        KnownBands.configure(KnownBands.defaults)
        BandDisplayState.bands = KnownBands.defaults
    }

    private fun prefs() =
        RuntimeEnvironment.getApplication()
            .getSharedPreferences(java.util.UUID.randomUUID().toString(), 0)

    @Test
    fun editsAndNewBandsPersistWithStableIdentityAndDriveStepAndGuide() {
        val p = prefs()
        val store = EditableBands(p)
        val fm = store.entries.first()
        val edited = fm.copy(band = fm.band.copy(label = "FM", low = 88000000), stepHz = 50000)
        store.save(edited)
        val custom =
            BandShortcut(
                FrequencyBand(400000000, 406000000, "Sondes"),
                403000000,
                ReceiverSettings(DemodMode.NFM),
                5000,
                "sondes",
            )
        store.save(custom)
        val loaded = EditableBands(p)
        assertEquals(edited, loaded.entries.single { it.id == fm.id })
        assertEquals(custom, loaded.entries.last())
        assertEquals(50000L, StepDefaults.forReceiver(100000000, DemodMode.WFM))
        assertEquals(5000L, StepDefaults.forReceiver(403000000, DemodMode.NFM))
        assertEquals(loaded.entries, BandDisplayState.bands)
        val narrow =
            custom.copy(
                band = FrequencyBand(402000000, 404000000, "Narrow sonde"),
                stepHz = 2500,
                id = "narrow",
            )
        loaded.save(narrow)
        assertEquals(2500L, StepDefaults.forReceiver(403000000, DemodMode.NFM))
    }

    @Test
    fun adjacentBandsApplyConfiguredModeDespiteOldMemories() {
        val prefs = prefs()
        val store = EditableBands(prefs)
        val usb =
            BandShortcut(
                FrequencyBand(430000000, 431000000, "USB test"),
                430500000,
                ReceiverSettings(DemodMode.USB),
                100,
                "usb",
            )
        val lsb =
            BandShortcut(
                FrequencyBand(431000001, 432000000, "LSB test"),
                431500000,
                ReceiverSettings(DemodMode.LSB),
                500,
                "lsb",
            )
        store.save(usb)
        store.save(lsb)
        val memories = BandMemories(prefs)
        listOf(usb, lsb).forEach { band ->
            val old =
                StationPreset(
                    "last",
                    "Last",
                    RadioConfig(band.entryHz),
                    ReceiverSettings(DemodMode.NFM),
                    zoom = 4f,
                    step = band.stepHz,
                )
            memories.remember(SavedRadioSession(old, true, 45f, true))
        }
        memories.flush()
        val reloaded = BandMemories(prefs)
        assertEquals(DemodMode.USB, reloaded.read(usb)!!.preset.receiver.mode)
        assertEquals(DemodMode.LSB, reloaded.read(lsb)!!.preset.receiver.mode)
        assertEquals(4f, reloaded.read(lsb)!!.preset.zoom)
        assertEquals(500L, reloaded.read(lsb)!!.preset.step)
        val changed = usb.copy(receiver = usb.receiver.copy(mode = DemodMode.LSB))
        store.save(changed)
        assertEquals(DemodMode.LSB, reloaded.read(changed)!!.preset.receiver.mode)
    }

    @Test
    fun invalidEditLeavesSavedAndActiveBandsIntact() {
        val p = prefs()
        val store = EditableBands(p)
        val before = store.entries
        try {
            store.save(before.first().copy(band = before.first().band.copy(label = "")))
            fail("accepted blank name")
        } catch (expected: IllegalArgumentException) {}
        assertEquals(before, store.entries)
        assertEquals(before, KnownBands.shortcuts)
        assertEquals(before, EditableBands(p).entries)
    }

    @Test
    fun corruptSavedBandsFallBackWithoutOverwritingOriginalData() {
        val p = prefs()
        p.edit().putString("editableBandsV1", "broken").commit()
        val store = EditableBands(p)
        assertNotNull(store.error)
        assertEquals(KnownBands.defaults, store.entries)
        assertEquals("broken", p.getString("editableBandsV1", null))
    }

    @Test
    fun myBandsSurviveEveryRegionChangeAndRecreation() {
        val prefs = prefs()
        val store = EditableBands(prefs)
        val mine =
            store.entries
                .first()
                .copy(id = "my-fm", band = store.entries.first().band.copy(label = "My local FM"))
        store.save(mine)
        for (selected in listOf(setOf("worldwide", "brazil"), setOf("europe"), emptySet())) {
            store.applyRegions(BandRegionSelection(selected))
            val recreated = EditableBands(prefs)
            assertEquals(selected, recreated.regions.selected)
            assertEquals(mine, recreated.entries.first())
            assertTrue(recreated.isPersonal(mine.id))
        }
        assertEquals(listOf(mine), store.entries)
        val removed = store.delete(mine)
        assertTrue(EditableBands(prefs).entries.isEmpty())
        store.undo(removed)
        assertEquals(listOf(mine), EditableBands(prefs).entries)
    }

    @Test
    fun regionalEditsDeletionAndMemoriesSurviveChangingCountry() {
        val prefs = prefs()
        val store = EditableBands(prefs)
        val europe = BandRegionSelection(setOf("europe", "germany"))
        store.applyRegions(europe)
        val regional = store.entries.first()
        val edited = regional.copy(band = regional.band.copy(label = "My edited preset"))
        store.save(edited)
        val memory =
            SavedRadioSession(
                StationPreset(
                    "last",
                    "Last",
                    RadioConfig(edited.entryHz),
                    edited.receiver,
                    step = edited.stepHz,
                ),
                true,
                50f,
                false,
            )
        store.memories.remember(memory, edited)
        store.memories.flush()
        store.applyRegions(BandRegionSelection(setOf("brazil")))
        val other = EditableBands(prefs)
        val brazil = other.entries.first()
        other.memories.remember(
            memory.copy(preset = memory.preset.copy(radio = RadioConfig(brazil.entryHz))),
            brazil,
        )
        other.memories.flush()
        val again = EditableBands(prefs)
        again.applyRegions(europe)
        assertEquals(edited, again.entries.first())
        assertEquals(memory, again.memories.read(edited))
        val removed = again.delete(edited)
        assertFalse(again.entries.any { it.id == edited.id })
        val cold = EditableBands(prefs)
        cold.applyRegions(cold.regions.copy(selected = emptySet()))
        cold.applyRegions(cold.regions.copy(selected = europe.selected))
        assertFalse(cold.entries.any { it.id == edited.id })
        assertNull(cold.memories.read(edited))
        again.undo(removed)
        assertEquals(edited, again.entries.first())
        assertEquals(memory, again.memories.read(edited))
    }

    @Test
    fun allRegionsFitAlongsideAnExistingFullLocalLibrary() {
        val prefs = prefs()
        val local = List(100) { KnownBands.defaults.first().copy(id = "local-$it") }
        prefs.edit().putString("editableBandsV1", EditableBands.encode(local)).commit()
        val store = EditableBands(prefs)
        store.applyRegions(BandRegionSelection(RegionalBands.regions.map { it.id }.toSet()))
        assertEquals(190, store.entries.size)
        assertEquals(local, store.entries.filter { store.isPersonal(it.id) })
        assertEquals(store.entries, EditableBands(prefs).entries)
    }

    @Test
    fun recoverOriginalAndRegionalPresetsWhilePreservingCustomBandsEditsRegionsAndOrder() {
        val prefs = prefs()
        val store = EditableBands(prefs)
        val active = setOf(RegionalBands.ORIGINAL, "worldwide", "brazil")
        store.applyRegions(BandRegionSelection(active))
        val original = KnownBands.defaults.first()
        val edited = KnownBands.defaults[1].copy(stepHz = 12500L)
        val mine = original.copy(id = "my-local", band = original.band.copy(label = "My local FM"))
        store.save(edited)
        store.save(mine)
        val regional = store.entries.first { it.id in RegionalBands.definitions }
        store.delete(original)
        store.delete(regional)
        store.applyRegions(store.regions.copy(selected = emptySet()))
        val cold = EditableBands(prefs)
        assertEquals(listOf(mine), cold.entries)
        assertEquals(2, cold.deletedPresetCount)
        assertEquals(1, cold.count(cold.regions, restoreDeleted = true))
        cold.applyRegions(cold.regions, restoreDeleted = true)
        assertEquals(listOf(mine), cold.entries)
        assertEquals(emptySet<String>(), cold.regions.selected)
        val reloaded = EditableBands(prefs)
        reloaded.applyRegions(reloaded.regions.copy(selected = active))
        assertEquals(original, reloaded.entries.first())
        assertEquals(edited, reloaded.entries[1])
        assertEquals(regional, reloaded.entries.single { it.id == regional.id })
        assertEquals(mine, reloaded.entries.single { it.id == mine.id })
        assertEquals(0, reloaded.deletedPresetCount)
        val before = reloaded.entries
        reloaded.applyRegions(reloaded.regions, restoreDeleted = true)
        assertEquals(before, reloaded.entries)
    }

    @Test
    fun restoreFitsAlongsideOneHundredPersonalBandsFromAnOlderBackup() {
        val prefs = prefs()
        val mine = List(100) { KnownBands.defaults.first().copy(id = "personal-$it") }
        prefs.edit().putString("editableBandsV1", EditableBands.encode(mine)).commit()
        val store = EditableBands(prefs)
        val all = BandRegionSelection(RegionalBands.regions.map { it.id }.toSet())
        store.applyRegions(all, restoreDeleted = true)
        val cold = EditableBands(prefs)
        assertEquals(197, cold.entries.size)
        assertEquals(mine, cold.entries.filter { cold.isPersonal(it.id) })
    }
}
