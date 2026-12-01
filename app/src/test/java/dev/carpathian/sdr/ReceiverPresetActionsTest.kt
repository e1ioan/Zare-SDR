package dev.carpathian.sdr

import dev.carpathian.sdr.core.*
import org.junit.Assert.*
import org.junit.Test

class ReceiverPresetActionsTest {
    private val preset =
        StationPreset(
            "test",
            "Test",
            RadioConfig(145500000, 1024000, 14),
            ReceiverSettings(DemodMode.NFM),
            zoom = 4f,
            step = 12500,
        )

    private class Harness {
        val events = mutableListOf<String>()
        var view: StationPreset? = null
        var pending: StationPreset? = null
        var launched: RadioConfig? = null
        val actions =
            ReceiverPresetActions(
                tune = { hz, force -> events.add("tune:$hz:$force") },
                applyView = {
                    view = it
                    events.add("view")
                },
                pending = {
                    pending = it
                    events.add("pending")
                },
                stop = { events.add("stop:$it") },
                launch = {
                    launched = it
                    events.add("launch")
                },
            )
    }

    @Test
    fun disconnectedHardwareSettingsStoreButRejectBeforeMutatingAnIncompatibleReceiver() {
        val saved = preset.copy(radio = preset.radio.copy(sampleRate = 2_000_000, gainIndex = null))
        val h = Harness()
        val active =
            RadioState(
                running = true,
                config = preset.radio,
                sourceCapabilities = BuiltInRtlSource.CAPABILITIES,
            )
        assertThrows(IllegalArgumentException::class.java) {
            h.actions.restore(active, saved, "restore")
        }
        assertTrue(h.events.isEmpty())
        h.actions.restore(active.copy(running = false), saved, "restore")
        assertEquals(saved, h.pending)
        assertEquals(listOf("view", "pending"), h.events)
        assertNull(h.launched)
    }

    @Test
    fun stoppedRestorePreparesSettingsWithoutStartingSource() {
        val h = Harness()
        h.actions.restore(RadioState(), preset, "restore")
        assertEquals(listOf("view", "pending"), h.events)
        assertEquals(preset, h.view)
        assertEquals(preset, h.pending)
        assertNull(h.launched)
    }

    @Test
    fun matchingLiveAcquisitionRetunesAndAppliesCompleteView() {
        val h = Harness()
        h.actions.restore(
            RadioState(running = true, config = preset.radio.copy(frequencyHz = 144000000)),
            preset,
            "restore",
        )
        assertEquals(listOf("tune:145500000:true", "view"), h.events)
        assertEquals(preset, h.view)
        assertNull(h.pending)
    }

    @Test
    fun rateOrGainChangesStopBeforePendingAndLaunch() {
        listOf(preset.radio.copy(sampleRate = 2048000), preset.radio.copy(gainIndex = 7)).forEach {
            before ->
            val h = Harness()
            h.actions.restore(RadioState(running = true, config = before), preset, "restore")
            assertEquals(listOf("stop:restore", "pending", "launch"), h.events)
            assertEquals(preset, h.pending)
            assertEquals(preset.radio, h.launched)
            assertNull(h.view)
        }
    }

    @Test
    fun replayAndTestTuneDigitallyWithoutHardwareRecenter() {
        listOf(
                RadioState(running = true, replay = true, config = preset.radio),
                RadioState(running = true, simulated = true, config = preset.radio),
            )
            .forEach { source ->
                val h = Harness()
                h.actions.restore(source, preset, "undo")
                assertEquals(listOf("tune:145500000:false", "view"), h.events)
            }
    }

    @Test
    fun fixedSourcesCannotBeRelaunchedOrRelabelled() {
        val source = RadioState(running = true, replay = true, config = preset.radio)
        listOf(
                preset.copy(radio = preset.radio.copy(sampleRate = 2048000)),
                preset.copy(radio = preset.radio.copy(gainIndex = 3)),
            )
            .forEach { p ->
                val h = Harness()
                try {
                    h.actions.restore(source, p, "undo")
                    fail("changed recorded acquisition")
                } catch (expected: IllegalArgumentException) {}
                assertTrue(h.events.isEmpty())
            }
        val h = Harness()
        try {
            h.actions.restore(source, preset, "undo", restartCenter = 144000000)
            fail("restarted replay")
        } catch (expected: IllegalArgumentException) {}
        assertTrue(h.events.isEmpty())
    }

    @Test
    fun acarsUndoRestartsAtPlanCenterAndKeepsListeningFrequency() {
        val h = Harness()
        h.actions.restore(
            RadioState(running = true, config = preset.radio),
            preset,
            "Undo ACARS preset",
            restartCenter = 145000000,
        )
        assertEquals(listOf("stop:Undo ACARS preset", "pending", "launch"), h.events)
        assertEquals(preset, h.pending)
        assertEquals(145000000L, h.launched!!.frequencyHz)
        assertEquals(preset.radio.sampleRate, h.launched!!.sampleRate)
    }

    @Test
    fun decoderGuardsCoverLockCaptureFinalizationAndBusyTransitions() {
        val ready = RadioState()
        assertTrue(decoderReconfigurationAllowed(ready, false, false))
        listOf(
                ready.copy(tuningLocked = true),
                ready.copy(capturing = true),
                ready.copy(audioRecording = true),
                ready.copy(audioFinalizing = true),
            )
            .forEach { assertFalse(decoderReconfigurationAllowed(it, false, false)) }
        assertFalse(decoderReconfigurationAllowed(ready, true, false))
        assertFalse(decoderReconfigurationAllowed(ready, false, true))
    }
}
