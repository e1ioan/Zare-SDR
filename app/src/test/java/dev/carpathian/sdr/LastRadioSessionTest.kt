package dev.carpathian.sdr

import android.content.Context
import dev.carpathian.sdr.core.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class LastRadioSessionTest {
    private fun prefs() =
        RuntimeEnvironment.getApplication().getSharedPreferences("resume-test", 0).also {
            it.edit().clear().commit()
        }

    @Test
    fun rspSnapshotAndLegacyPreferencesRetainTheActualRate() {
        for (rate in listOf(2_000_000, 5_120_000)) {
            val prefs = prefs()
            val live =
                RadioState(
                    running = true,
                    rsp = true,
                    config = RadioConfig(130_875_000, rate),
                    sourceCapabilities = RspSource.CAPABILITIES,
                )
            val config = live.savedRadioConfig(130_875_000, 1_024_000, 14)
            assertEquals(rate, config.sampleRate)
            assertNull(config.gainIndex)
            val saved =
                SavedRadioSession(
                    StationPreset("rsp", "RSP", config, ReceiverSettings(mode = DemodMode.AM))
                )
            LastRadioSession(prefs).apply {
                update(saved)
                flush()
            }
            assertEquals(saved, LastRadioSession(prefs).read())
            prefs
                .edit()
                .remove("lastReceiverV1")
                .putInt("rate", rate)
                .putString("frequency", "130.875000")
                .commit()
            assertEquals(rate, LastRadioSession(prefs).read().preset.radio.sampleRate)
            val stopped = live.copy(running = false)
            assertNull(selectedReceiverCapabilities(RuntimeEnvironment.getApplication(), stopped))
        }
    }

    @Test
    fun exactListeningFrequencyAndAllSettingsRoundTrip() {
        val prefs = prefs()
        val store = LastRadioSession(prefs)
        val p =
            StationPreset(
                "last",
                "Last session",
                RadioConfig(446081929, 2048000, 17),
                ReceiverSettings(mode = DemodMode.USB, ssbBandwidthHz = 2400),
                .71f,
                true,
                7.5f,
                -92f,
                false,
                100,
                true,
            )
        val expected = SavedRadioSession(p, false, 62f, false, "zone-id", "channel-id", "Channels")
        store.update(expected)
        store.flush()
        assertEquals(expected, LastRadioSession(prefs).read())
    }

    @Test
    fun gestureCoalescingKeepsFinalValueAndNullZone() {
        val prefs = prefs()
        val store = LastRadioSession(prefs)
        val p = store.read().preset
        repeat(100) { store.update(SavedRadioSession(p.copy(zoom = 1f + it / 10f), zone = "old")) }
        store.update(SavedRadioSession(p.copy(zoom = 8f), zone = null))
        store.flush()
        assertEquals(8f, LastRadioSession(prefs).read().preset.zoom)
        assertNull(LastRadioSession(prefs).read().zone)
    }

    @Test
    fun upgradesLegacyPreferencesWithoutDiscardingModeOrFrequency() {
        val prefs = prefs()
        prefs
            .edit()
            .putString("frequency", "437.625123")
            .putString("demodMode", "NFM")
            .putInt("rate", 2048000)
            .apply()
        val read = LastRadioSession(prefs).read()
        assertEquals(437625123, read.preset.radio.frequencyHz)
        assertEquals(DemodMode.NFM, read.preset.receiver.mode)
        assertEquals(2048000, read.preset.radio.sampleRate)
    }

    @Test
    fun corruptSnapshotFallsBackAndDoesNotStartReception() {
        val prefs = prefs()
        prefs
            .edit()
            .putString("lastReceiverV1", "broken")
            .putString("lastDestinationV1", "unknown")
            .putFloat("displayRange", Float.NaN)
            .apply()
        val read = LastRadioSession(prefs).read()
        assertEquals(100000000, read.preset.radio.frequencyHz)
        assertEquals("Radio", read.destination)
        assertEquals(45f, read.range)
        val radio = RadioController()
        radio.restoreOnce(read.preset)
        assertFalse(radio.state.value.running)
        assertEquals(read.preset.radio, radio.state.value.config)
        radio.setVolume(.9f)
        radio.restoreOnce(read.preset)
        assertEquals(.9f, radio.state.value.volume)
    }

    @Test
    fun satelliteDestinationRestoresWithoutStartingReception() {
        val prefs = prefs()
        val saved = LastRadioSession(prefs).read().copy(destination = "Satellites")
        LastRadioSession(prefs).apply {
            update(saved)
            flush()
        }
        val restored = LastRadioSession(prefs).read()
        assertEquals("Satellites", restored.destination)
        val radio = RadioController()
        radio.restoreOnce(restored.preset)
        assertFalse(radio.state.value.running)
        assertFalse(radio.state.value.precisionTracking)
    }

    @Test
    fun recreationCannotOverwriteActivePlaybackSettings() {
        val p = LastRadioSession(prefs()).read().preset
        val radio = RadioController()
        radio.setVolume(.8f)
        radio.setReceiver(ReceiverSettings(mode = DemodMode.AM))
        radio.restoreOnce(p, playerActive = true)
        assertEquals(.8f, radio.state.value.volume)
        assertEquals(DemodMode.AM, radio.state.value.receiver.mode)
    }
}
