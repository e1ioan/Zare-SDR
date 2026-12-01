package dev.carpathian.sdr

import dev.carpathian.sdr.core.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class BandMemoriesTest {
    private fun prefs() =
        RuntimeEnvironment.getApplication().getSharedPreferences("bands-test", 0).also {
            it.edit().clear().commit()
        }

    private fun session(hz: Long) =
        SavedRadioSession(
            StationPreset(
                "last",
                "Last session",
                RadioConfig(hz, 2048000, 17),
                ReceiverSettings(
                    KnownBands.shortcuts
                        .firstOrNull { hz in it.band.low..it.band.high }
                        ?.receiver
                        ?.mode ?: DemodMode.USB,
                    ssbBandwidthHz = 2400,
                ),
                .71f,
                true,
                7.5f,
                -92f,
                false,
                100,
                true,
            ),
            false,
            62f,
            false,
            "zone-id",
            "channel-id",
        )

    @Test
    fun independentlyRestoresEverySettingInEachBandAfterProcessRecreation() {
        val prefs = prefs()
        val store = BandMemories(prefs)
        val expected = KnownBands.shortcuts.map { session(it.entryHz + 123) }
        expected.forEach(store::remember)
        store.flush()
        val recreated = BandMemories(prefs)
        KnownBands.shortcuts.zip(expected).forEach { (band, value) ->
            assertEquals(value, recreated.read(band))
        }
    }

    @Test
    fun rapidChangesKeepFinalChannelZoomAndNullSelectionWithoutOverwritingOtherBand() {
        val prefs = prefs()
        val store = BandMemories(prefs)
        val fm = KnownBands.shortcuts.first()
        val pmr = KnownBands.shortcuts.last()
        val other = session(pmr.entryHz)
        store.remember(other)
        repeat(100) {
            store.remember(
                session(fm.entryHz + it).let { s ->
                    s.copy(preset = s.preset.copy(zoom = 1f + it / 10f))
                }
            )
        }
        val final = session(fm.entryHz + 999).copy(zone = null, channel = null)
        store.remember(final)
        store.flush()
        val restored = BandMemories(prefs)
        assertEquals(final, restored.read(fm))
        assertEquals(other, restored.read(pmr))
    }

    @Test
    fun unknownFrequenciesAndCorruptEntriesDoNotReplaceValidBand() {
        val prefs = prefs()
        val store = BandMemories(prefs)
        val fm = KnownBands.shortcuts.first()
        val value = session(fm.entryHz)
        store.remember(value)
        store.remember(session(200000000))
        store.flush()
        assertEquals(value, BandMemories(prefs).read(fm))
        assertNull(store.read(KnownBands.shortcuts.last()))
        prefs.edit().putString("bandMemoriesV1", "broken").commit()
        assertNull(BandMemories(prefs).read(fm))
    }
}
