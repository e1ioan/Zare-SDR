package dev.carpathian.sdr

import android.content.Context
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class DecoderSelectionTest {
    private val names = listOf("RDS", "SSTV", "APRS", "AIS", "ADSB", "RS41", "ISM", "DMR")

    private class Fixture(names: List<String>, allowConcurrent: Boolean = false) {
        val enabled = names.associateWith { false }.toMutableMap()
        val events = mutableListOf<String>()
        val selection =
            DecoderSelection(
                names.associateWith { id ->
                    DecoderSwitch(
                        { enabled.getValue(id) },
                        { value ->
                            enabled[id] = value
                            events.add("$id:$value")
                            check(allowConcurrent || enabled.values.count { it } <= 1)
                        },
                    )
                }
            )
    }

    private fun context() =
        RuntimeEnvironment.getApplication().also {
            it.getSharedPreferences("radio", Context.MODE_PRIVATE).edit().clear().commit()
        }

    @Test
    fun diagnosticSelectionRestoresTheOperatorAndEndsOnSourceChange() {
        val f = Fixture(names, allowConcurrent = true)
        val tuning = DecoderTuning(162000000, 5120000, dev.carpathian.sdr.core.DemodMode.NFM)
        f.selection.setEnabled("AIS", true, tuning)
        val run = f.selection.beginPerformanceRun(tuning)
        assertTrue("AIS" in run && "APRS" in run && "ADSB" !in run)
        assertEquals(run.toSet(), f.enabled.filterValues { it }.keys)
        assertEquals("AIS", f.selection.active.value)
        f.selection.endPerformanceRun()
        assertEquals(setOf("AIS"), f.enabled.filterValues { it }.keys)
        f.selection.beginPerformanceRun(tuning)
        f.selection.sourceStopped()
        assertTrue(f.selection.performanceDecoders.value.isEmpty())
        assertFalse(f.enabled.values.any { it })
    }

    @Test
    fun restoredSelectionReplacesProcessStateWithoutOverwritingImportedPreference() {
        val ctx = context()
        val f = Fixture(names)
        f.selection.restore(ctx)
        f.selection.setEnabled("RDS", true)
        ctx.getSharedPreferences("radio", 0).edit().putString("selectedDecoderV1", "AIS").commit()
        f.selection.resetRestoration()
        assertTrue(f.enabled.values.none { it })
        assertEquals(
            "AIS",
            ctx.getSharedPreferences("radio", 0).getString("selectedDecoderV1", null),
        )
        f.selection.restore(ctx)
        assertEquals("AIS", f.selection.active.value)
        assertEquals(listOf("AIS"), f.enabled.filterValues { it }.keys.toList())
    }

    @Test
    fun everyTransitionDisablesOldWorkerBeforeEnablingNewWithoutClearingResults() {
        val f = Fixture(names)
        for (from in names) for (to in names) {
            f.selection.setEnabled(from, true)
            f.events.clear()
            f.selection.setEnabled(to, true)
            assertEquals(to, f.selection.active.value)
            assertEquals(listOf(to), f.enabled.filterValues { it }.keys.toList())
            if (from != to) assertEquals(listOf("$from:false", "$to:true"), f.events)
        }
        f.selection.setEnabled(f.selection.active.value!!, false)
        assertNull(f.selection.active.value)
        assertFalse(f.enabled.values.any { it })
    }

    @Test
    fun choiceSurvivesColdProcessAndActivityRestoreDoesNotReplaceLiveSelection() {
        val ctx = context()
        val f = Fixture(names)
        f.selection.restore(ctx)
        f.selection.setEnabled("RS41", true)
        val next = Fixture(names)
        next.selection.restore(ctx)
        assertEquals("RS41", next.selection.active.value)
        next.selection.setEnabled("AIS", true)
        next.selection.restore(ctx)
        assertEquals("AIS", next.selection.active.value)
        next.selection.setEnabled("AIS", false)
        val stopped = Fixture(names)
        stopped.selection.restore(ctx)
        assertNull(stopped.selection.active.value)
    }

    @Test
    fun oldRdsPreferenceMigratesAndCannotReactivateBesideAnotherDecoder() {
        val ctx = context()
        val prefs = ctx.getSharedPreferences("radio", 0)
        prefs.edit().putBoolean("rdsEnabledV1", true).commit()
        val f = Fixture(names)
        f.selection.restore(ctx)
        assertEquals("RDS", f.selection.active.value)
        f.selection.setEnabled("ADSB", true)
        assertFalse(prefs.getBoolean("rdsEnabledV1", true))
        val next = Fixture(names)
        next.selection.restore(ctx)
        assertEquals("ADSB", next.selection.active.value)
        assertFalse(next.enabled.getValue("RDS"))
    }

    @Test
    fun coldRestoreRetainsIneligibleSelectionWithAReason() {
        val ctx = context()
        ctx.getSharedPreferences("radio", 0).edit().putString("selectedDecoderV1", "ADSB").commit()
        val f = Fixture(names)
        f.selection.restore(
            ctx,
            DecoderTuning(100000000, 1024000, dev.carpathian.sdr.core.DemodMode.WFM),
        )
        assertEquals("ADSB", f.selection.active.value)
        assertNotNull(f.selection.unavailableReason.value)
        assertFalse(f.enabled.values.any { it })
    }

    @Test
    fun dmrUndoRestoresSlotAndFiltersWithCompatibleTuning() {
        var options =
            dev.carpathian.sdr.core.decoders.voice.VoiceOptions(
                2,
                4,
                19535,
                ignorePrivacyMute = true,
            )
        val original = options.copy(ignorePrivacyMute = false)
        var enabled = false
        val selection =
            DecoderSelection(
                mapOf("DMR" to DecoderSwitch({ enabled }, { enabled = it })),
                voiceOptions = { options },
                restoreVoiceOptions = { options = it },
            )
        val tuning = DecoderTuning(433000000, 1024000, dev.carpathian.sdr.core.DemodMode.NFM)
        selection.setEnabled("DMR", true, tuning)
        val saved = selection.snapshot()
        selection.setEnabled("DMR", false)
        options = dev.carpathian.sdr.core.decoders.voice.VoiceOptions()
        selection.restoreSession(saved, tuning)
        assertTrue(enabled)
        assertEquals(original, options)
        selection.pcmSourceStarted()
        assertFalse(enabled)
    }
}
