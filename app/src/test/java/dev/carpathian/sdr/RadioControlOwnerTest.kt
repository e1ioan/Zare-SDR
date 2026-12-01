package dev.carpathian.sdr

import dev.carpathian.sdr.core.*
import dev.carpathian.sdr.core.decoders.voice.VoiceOptions
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class RadioControlOwnerTest {
    @Test
    fun appearancePreferencesRoundTripWithConfiguration() {
        val backup =
            ConfigurationBackup(
                emptyList(),
                emptyList(),
                emptyList(),
                mapOf("blackThemeV1" to true, "batteryIndicatorV1" to false),
                true,
            )
        val result = BackupFormat.decode(BackupFormat.encode(backup))
        assertEquals(true, result.radio["blackThemeV1"])
        assertEquals(false, result.radio["batteryIndicatorV1"])
        assertFalse(ReceiverAppearance().black)
        assertTrue(ReceiverAppearance().battery)
    }

    @Test
    fun lockedServiceAdmissionClosesRejectedSourceBeforeStartingHardware() {
        var closed = false
        val source =
            object : SdrSource by TestToneSource() {
                override fun close() {
                    closed = true
                }
            }
        val radio = RadioService.radio
        radio.lockTuning(true)
        try {
            val result = runCatching {
                RadioService.start(
                    RuntimeEnvironment.getApplication(),
                    source,
                    RadioConfig(100_000_000, 1_024_000),
                    true,
                )
            }
            assertTrue(result.isFailure)
            assertTrue(result.exceptionOrNull()?.message.orEmpty().contains("locked"))
            assertTrue(closed)
            assertFalse(radio.state.value.running)
        } finally {
            radio.lockTuning(false)
        }
    }

    @Test
    fun lockedReceiverGainAndCaptureRequestsHaveNoSideEffects() {
        val radio = RadioController()
        radio.lockTuning(true)
        val before = radio.state.value
        val prefs = RuntimeEnvironment.getApplication().getSharedPreferences("lock-test", 0)
        prefs.edit().clear().commit()
        val requested = ReceiverSettings(DemodMode.NFM)
        assertTrue(runCatching { radio.setReceiver(requested) }.isFailure)
        radio.configureUserReceiver(requested, prefs)
        assertTrue(prefs.all.isEmpty())
        assertTrue(runCatching { radio.requestGain(14) }.isFailure)
        assertTrue(runCatching { radio.requestRfControls(emptyMap()) }.isFailure)
        val target =
            File(RuntimeEnvironment.getApplication().cacheDir, "locked-must-not-create.sigmf")
        assertTrue(runCatching { radio.captureSigMf(target, 5) }.isFailure)
        assertFalse(target.exists())
        assertEquals(before, radio.state.value)
    }

    @Test
    fun lockedDmrUserOptionsAndKeySelectionAreRejectedButOwnerRestoreWorks() = runBlocking {
        val radio = RadioController()
        val before = radio.dmr.host.options()
        radio.lockTuning(true)
        radio.dmr.choose(before.copy(slot = 2))
        assertEquals(before, radio.dmr.host.options())
        assertTrue(runCatching { radio.dmr.selectSavedKey(null, 145_000_000) }.isFailure)
        radio.dmr.restoreOptions(before.copy(slot = 1))
        assertEquals(1, radio.dmr.host.options().slot)
    }

    @Test
    fun stoppedOwnerCleanupAudioAndColdRestoreDoNotGetTrappedByLock() {
        val radio = RadioController()
        radio.lockTuning(true)
        radio.setVolume(.2f)
        radio.setMuted(true)
        radio.stop("User Stop")
        assertTrue(radio.state.value.tuningLocked)
        assertEquals(.2f, radio.state.value.volume)
        assertTrue(radio.state.value.muted)
        val restored =
            StationPreset(
                "p",
                "P",
                RadioConfig(144_390_000),
                ReceiverSettings(DemodMode.NFM),
                locked = true,
            )
        radio.restoreOnce(restored)
        assertEquals(DemodMode.NFM, radio.state.value.receiver.mode)
        assertTrue(radio.state.value.tuningLocked)
        assertFalse(radio.state.value.running)
    }
}
